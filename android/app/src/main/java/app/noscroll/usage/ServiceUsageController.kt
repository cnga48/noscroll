package app.noscroll.usage

import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

fun interface MonotonicTimeSource {
    fun elapsedRealtimeMillis(): Long
}

fun interface WallTimeSource {
    fun wallTimeMillis(): Long
}

/** Supplies local calendar periods and the next local midnight for a wall time. */
interface LocalDayProvider {
    fun dayAt(wallTimeMillis: Long): ServiceDailyLimitDay
    fun nextBoundaryAfter(wallTimeMillis: Long): Long
}

private class SystemLocalDayProvider : LocalDayProvider {
    override fun dayAt(wallTimeMillis: Long): ServiceDailyLimitDay {
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(wallTimeMillis).atZone(zone).toLocalDate()
        return ServiceDailyLimitDay(date.toString(), date.toEpochDay())
    }

    override fun nextBoundaryAfter(wallTimeMillis: Long): Long {
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(wallTimeMillis).atZone(zone).toLocalDate()
        return date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** Result of attempting to start a usage session, carrying the current service state. */
data class SessionStartResult(
    val started: Boolean,
    val state: ServiceDailyLimitState,
)

/**
 * Owns at most one in-memory usage session. It deliberately has no Activity,
 * WebView, timer, or persisted active-session dependency; the host calls the
 * explicit lifecycle methods and schedules [checkpoint] itself.
 */
class ServiceUsageController(
    private val store: ServiceUsageStore,
    private val monotonicTime: MonotonicTimeSource = MonotonicTimeSource {
        SystemClock.elapsedRealtime()
    },
    private val wallTime: WallTimeSource = WallTimeSource { System.currentTimeMillis() },
    private val days: LocalDayProvider = SystemLocalDayProvider(),
) {
    // MainActivity should use these queued entry points. They sample both
    // clocks before enqueueing, then perform synchronous preference commits on
    // this one worker in call order. Never create a second Controller for the
    // same preference file.
    private val commandQueue: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "noscroll-usage").apply { isDaemon = true }
    }

    private data class TimeSample(val elapsed: Long, val wall: Long)

    private fun sample() = TimeSample(monotonicTime.elapsedRealtimeMillis(), wallTime.wallTimeMillis())

    fun enqueueStartSession(serviceId: String): CompletableFuture<Boolean> {
        val at = sample()
        return commandQueue.submitFuture { startSessionAt(serviceId, at) }
    }

    fun enqueueStartSessionWithState(serviceId: String): CompletableFuture<SessionStartResult> {
        val at = sample()
        return commandQueue.submitFuture { startSessionWithStateAt(serviceId, at) }
    }

    fun enqueueUnlockForCurrentDay(serviceId: String): CompletableFuture<ServiceDailyLimitState> {
        val at = sample()
        return commandQueue.submitFuture { unlockAt(serviceId, at) }
    }

    fun enqueueMillisUntilNextDayBoundary(): CompletableFuture<Long> {
        val now = wallTime.wallTimeMillis()
        return commandQueue.submitFuture { (days.nextBoundaryAfter(now) - now).coerceAtLeast(1L) }
    }

    fun enqueueCheckpoint(): CompletableFuture<ServiceDailyLimitState?> {
        val at = sample()
        return commandQueue.submitFuture { checkpointAt(at) }
    }

    fun enqueueStopSession(): CompletableFuture<ServiceDailyLimitState?> {
        // Publish the logical close immediately, even while an earlier disk
        // operation occupies the worker. The sample still bounds final usage.
        pendingStopRequests.incrementAndGet()
        val at = sample()
        return commandQueue.submitFuture {
            try { stopAt(at) }
            finally { pendingStopRequests.decrementAndGet() }
        }
    }

    /** Stops the active session, flushes pending Store writes, then clears both service records. */
    fun enqueueClearDailyUsage(): CompletableFuture<Unit> {
        pendingStopRequests.incrementAndGet()
        val at = sample()
        return commandQueue.submitFuture {
            try {
                clearDailyUsageAt(at)
            } finally {
                pendingStopRequests.decrementAndGet()
            }
        }
    }

    /** Holds the Controller monitor across stop and clear so synchronous callers cannot interleave. */
    @Synchronized
    private fun clearDailyUsageAt(at: TimeSample) {
        // stopAt uses the same reentrant Controller monitor.
        stopAt(at)
        store.clearAll()
    }

    fun enqueueConfigureLimit(serviceId: String, enabled: Boolean, limitSeconds: Long): CompletableFuture<ServiceDailyLimitState> {
        val at = sample()
        return commandQueue.submitFuture { configureAt(serviceId, enabled, limitSeconds, at) }
    }

    /** A host can schedule its next tick no later than this remaining duration. */
    @Synchronized
    fun millisUntilLimit(serviceId: String): Long? = stateFor(serviceId).remainingLimitMilliseconds

    fun enqueueMillisUntilLimit(serviceId: String): CompletableFuture<Long?> =
        commandQueue.submitFuture { millisUntilLimit(serviceId) }

    /** Reads the complete persisted state in command order, checkpointing an active session as [stateFor] does. */
    fun enqueueStateFor(serviceId: String): CompletableFuture<ServiceDailyLimitState> =
        commandQueue.submitFuture { stateFor(serviceId) }

    /** Queue shutdown is for final owner teardown; an Activity should retain one controller. */
    fun close() { commandQueue.shutdown() }

    private data class Session(
        val serviceId: String,
        var day: ServiceDailyLimitDay,
        var lastElapsedRealtimeMillis: Long,
        var lastWallTimeMillis: Long,
        var pendingCredit: PendingCredit? = null,
    )

    private data class PendingCredit(val day: ServiceDailyLimitDay, val milliseconds: Long)

    /** Frozen stop-time checkpoint retained until Store persistence succeeds. */
    private data class PendingStop(val session: Session, val sample: TimeSample)

    @Volatile private var session: Session? = null
    private val pendingStops = mutableMapOf<String, PendingStop>()
    private val pendingStopRequests = AtomicInteger(0)

    fun activeServiceId(): String? = if (pendingStopRequests.get() > 0) null else session?.serviceId

    /**
     * Starts a session if that service's limit is enabled and not reached.
     * Repeated starts for the active service are idempotent. Starting another
     * service checkpoints and closes the previous one first.
     */
    @Synchronized
    fun startSession(serviceId: String): Boolean {
        return startSessionAt(serviceId, sample())
    }

    @Synchronized
    private fun startSessionAt(serviceId: String, at: TimeSample): Boolean {
        requireSupportedService(serviceId)
        if (session?.serviceId == serviceId) return true
        return startSessionWithStateAt(serviceId, at).started
    }

    @Synchronized
    private fun startSessionWithStateAt(serviceId: String, at: TimeSample): SessionStartResult {
        requireSupportedService(serviceId)
        if (session?.serviceId == serviceId) {
            val activeState = checkpointInternal(at) ?: store.stateFor(serviceId, days.dayAt(at.wall))
            return SessionStartResult(session?.serviceId == serviceId, activeState)
        }
        stopSessionInternal(at)
        retryPendingStop(serviceId)

        val wallNow = at.wall
        val state = store.stateFor(serviceId, days.dayAt(wallNow))
        if (!state.dailyLimitEnabled || state.isLocked) return SessionStartResult(false, state)

        // Use the period actually held by the store. A clock rollback can make
        // the current local date older than the saved high-water period.
        session = Session(
            serviceId = serviceId,
            day = ServiceDailyLimitDay(state.localDayKey, state.daySequence),
            lastElapsedRealtimeMillis = at.elapsed,
            lastWallTimeMillis = wallNow,
        )
        return SessionStartResult(true, state)
    }

    /** Lifts today's lock for one service without modifying its limit or usage. */
    @Synchronized
    fun unlockForCurrentDay(serviceId: String): ServiceDailyLimitState =
        unlockAt(serviceId, sample())

    @Synchronized
    private fun unlockAt(serviceId: String, at: TimeSample): ServiceDailyLimitState {
        requireSupportedService(serviceId)
        retryPendingStop(serviceId)
        return store.unlockForCurrentDay(serviceId, days.dayAt(at.wall))
    }

    /** Checkpoints and closes the active session, if any. */
    @Synchronized
    fun stopSession(): ServiceDailyLimitState? {
        pendingStopRequests.incrementAndGet()
        return try { stopAt(sample()) }
        finally { pendingStopRequests.decrementAndGet() }
    }

    @Synchronized
    private fun stopAt(at: TimeSample): ServiceDailyLimitState? {
        val finalState = stopSessionInternal(at)
        retryPendingStops()
        return finalState
    }

    /**
     * Records elapsed monotonic time since the previous checkpoint. A normal
     * local-midnight crossing is split using the paired wall-time samples. If
     * wall time jumps so that the boundary cannot be located, the measured
     * monotonic interval is assigned once to the newly observed local day.
     */
    @Synchronized
    fun checkpoint(): ServiceDailyLimitState? = checkpointAt(sample())

    @Synchronized
    private fun checkpointAt(at: TimeSample): ServiceDailyLimitState? = checkpointInternal(at)

    /**
     * Checkpoints and closes a matching active session before changing its
     * preference. The host may call [startSession] again after rechecking UI
     * visibility and lifecycle conditions.
     */
    @Synchronized
    fun configureLimit(
        serviceId: String,
        enabled: Boolean,
        limitSeconds: Long,
    ): ServiceDailyLimitState {
        return configureAt(serviceId, enabled, limitSeconds, sample())
    }

    @Synchronized
    private fun configureAt(serviceId: String, enabled: Boolean, limitSeconds: Long, at: TimeSample): ServiceDailyLimitState {
        requireSupportedService(serviceId)
        if (session?.serviceId == serviceId) stopSessionInternal(at)
        retryPendingStop(serviceId)
        val wallNow = at.wall
        return store.configureLimit(serviceId, days.dayAt(wallNow), enabled, limitSeconds)
    }

    /** Returns current persisted state, checkpointing first if this service is active. */
    @Synchronized
    fun stateFor(serviceId: String): ServiceDailyLimitState {
        requireSupportedService(serviceId)
        if (session?.serviceId == serviceId) checkpointInternal(sample())
        retryPendingStop(serviceId)
        val wallNow = wallTime.wallTimeMillis()
        return store.stateFor(serviceId, days.dayAt(wallNow))
    }

    private fun stopSessionInternal(at: TimeSample): ServiceDailyLimitState? {
        val active = session
        if (active == null) return null

        // Close logically before touching disk. A failure must never leave this
        // session running while the host is paused or another screen is shown.
        session = null
        return try {
            checkpointSession(active, at)
        } catch (failure: RuntimeException) {
            pendingStops[active.serviceId] = PendingStop(active, at)
            throw failure
        }
    }

    private fun checkpointInternal(at: TimeSample): ServiceDailyLimitState? {
        val active = session ?: return null
        return checkpointSession(active, at)
    }

    private fun checkpointSession(active: Session, at: TimeSample): ServiceDailyLimitState? {
        val elapsedNow = at.elapsed
        val wallNow = at.wall
        active.pendingCredit?.let { credit ->
            // A failed write of the pre-midnight piece is retried first. Then
            // finish the post-midnight piece that belonged to that same sample.
            store.stateFor(active.serviceId, credit.day)
            val credited = store.recordUsage(active.serviceId, credit.day, credit.milliseconds)
            active.pendingCredit = null
            active.day = ServiceDailyLimitDay(credited.localDayKey, credited.daySequence)
            if (credited.isLocked) { session = null; return credited }
        }
        val elapsedDelta = (elapsedNow - active.lastElapsedRealtimeMillis).coerceAtLeast(0)
        val observedDay = days.dayAt(wallNow)

        val updated = try { when {
            observedDay.daySequence > active.day.daySequence && elapsedDelta > 0 -> {
                recordAcrossDayBoundary(active, observedDay, elapsedDelta, wallNow)
            }
            observedDay.daySequence > active.day.daySequence -> {
                store.stateFor(active.serviceId, observedDay)
            }
            else -> store.recordUsage(active.serviceId, active.day, elapsedDelta)
        } } catch (failure: RuntimeException) {
            // Advance only when the pending state already includes this sample,
            // or the midnight split retained its remaining piece in memory.
            // A failed retry must not discard later elapsed time.
            val represented = (failure as? UsagePersistenceException)?.attemptedUsageIsPending == true ||
                active.pendingCredit != null
            if (represented) {
                active.lastElapsedRealtimeMillis = elapsedNow
                active.lastWallTimeMillis = wallNow
            }
            throw failure
        }

        active.day = ServiceDailyLimitDay(updated.localDayKey, updated.daySequence)
        active.lastElapsedRealtimeMillis = elapsedNow
        active.lastWallTimeMillis = wallNow
        if (updated.isLocked && session === active) session = null
        return updated
    }

    private fun retryPendingStop(serviceId: String) {
        val pending = pendingStops[serviceId] ?: return
        checkpointSession(pending.session, pending.sample)
        pendingStops.remove(serviceId)
    }

    private fun retryPendingStops() {
        pendingStops.keys.toList().forEach(::retryPendingStop)
    }

    private fun recordAcrossDayBoundary(
        active: Session,
        newDay: ServiceDailyLimitDay,
        elapsedDelta: Long,
        wallNow: Long,
    ): ServiceDailyLimitState {
        val wallDelta = wallNow - active.lastWallTimeMillis
        val boundary = days.nextBoundaryAfter(active.lastWallTimeMillis)
        val wallAndMonotonicAgree = wallDelta >= 0 &&
            abs(wallDelta - elapsedDelta) <= MAX_CLOCK_SAMPLE_DIFFERENCE_MS
        val boundaryFallsInsideInterval =
            boundary > active.lastWallTimeMillis && boundary <= wallNow
        val isSingleNaturalDay = newDay.daySequence - active.day.daySequence == 1L

        if (wallAndMonotonicAgree && boundaryFallsInsideInterval && isSingleNaturalDay) {
            val beforeMidnight = (boundary - active.lastWallTimeMillis)
                .coerceIn(0, elapsedDelta)
            val afterMidnight = elapsedDelta - beforeMidnight
            try {
                if (beforeMidnight > 0) store.recordUsage(active.serviceId, active.day, beforeMidnight)
            } catch (failure: RuntimeException) {
                active.pendingCredit = PendingCredit(newDay, afterMidnight)
                throw failure
            }

            val advanced = try {
                store.stateFor(active.serviceId, newDay)
            } catch (failure: RuntimeException) {
                // If persisting the day advance failed, the new day currently
                // contains only its reset state. Preserve its measured piece
                // in memory until the pending reset write can be retried.
                active.pendingCredit = PendingCredit(newDay, afterMidnight)
                throw failure
            }
            return if (afterMidnight > 0) {
                store.recordUsage(
                    active.serviceId,
                    ServiceDailyLimitDay(advanced.localDayKey, advanced.daySequence),
                    afterMidnight,
                )
            } else {
                advanced
            }
        }

        // Wall-clock jumps and timezone changes can make the exact boundary
        // unobservable. Keep the monotonic total once, under the day observed
        // at this checkpoint; do not invent, lose, or double elapsed time.
        return store.recordUsage(active.serviceId, newDay, elapsedDelta)
    }

    private fun requireSupportedService(serviceId: String) {
        require(serviceId == ServiceUsageStore.INSTAGRAM || serviceId == ServiceUsageStore.YOUTUBE) {
            "Unsupported service: $serviceId"
        }
    }

    companion object {
        private const val MAX_CLOCK_SAMPLE_DIFFERENCE_MS = 2_000L
    }
}

private fun <T> ExecutorService.submitFuture(block: () -> T): CompletableFuture<T> =
    CompletableFuture<T>().also { result ->
        execute {
            try { result.complete(block()) }
            catch (failure: Throwable) { result.completeExceptionally(failure) }
        }
    }
