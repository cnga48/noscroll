package app.noscroll.usage

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.CountDownLatch

class ServiceUsageControllerTest {

    private class MemoryValues : UsagePreferenceValues {
        private val records = mutableMapOf<String, String>()
        val snapshots = mutableListOf<Map<String, String>>()
        var failNextPut = false
        var successfulPutsBeforeFailure: Int? = null
        var beforeNextPut: (() -> Unit)? = null

        override fun get(key: String): String? = records[key]

        override fun put(key: String, value: String): Boolean {
            records[key] = value
            snapshots += records.toMap()
            beforeNextPut?.let { beforeNextPut = null; it() }
            successfulPutsBeforeFailure?.let { remaining ->
                if (remaining == 0) { successfulPutsBeforeFailure = null; return false }
                successfulPutsBeforeFailure = remaining - 1
            }
            if (failNextPut) { failNextPut = false; return false }
            return true
        }
    }

    private class FakeTime(var wall: Long) : MonotonicTimeSource, WallTimeSource {
        private var elapsed = 50_000L

        override fun elapsedRealtimeMillis(): Long = elapsed
        override fun wallTimeMillis(): Long = wall

        fun advance(milliseconds: Long) {
            require(milliseconds >= 0)
            elapsed += milliseconds
            wall += milliseconds
        }

        fun advanceMonotonicOnly(milliseconds: Long) {
            require(milliseconds >= 0)
            elapsed += milliseconds
        }

        fun setWallTime(wallTimeMillis: Long) {
            wall = wallTimeMillis
        }
    }

    private class UtcDayProvider : LocalDayProvider {
        override fun dayAt(wallTimeMillis: Long): ServiceDailyLimitDay {
            val date = Instant.ofEpochMilli(wallTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
            return ServiceDailyLimitDay(date.toString(), date.toEpochDay())
        }

        override fun nextBoundaryAfter(wallTimeMillis: Long): Long {
            val date = Instant.ofEpochMilli(wallTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
            return date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
    }

    private data class Harness(
        val values: MemoryValues,
        val store: ServiceUsageStore,
        val time: FakeTime,
        val controller: ServiceUsageController,
    )

    private fun harness(wallTimeMillis: Long = utc("2026-12-25T12:00:00Z")): Harness {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        val time = FakeTime(wallTimeMillis)
        val controller = ServiceUsageController(store, time, time, UtcDayProvider())
        return Harness(values, store, time, controller)
    }

    @Test
    fun disabledLimitDoesNotStartSession() {
        val h = harness()
        assertFalse(h.controller.startSession("instagram"))
        assertNull(h.controller.activeServiceId())
    }

    @Test
    fun enabledLimitStartsSession() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.startSession("instagram"))
        assertEquals("instagram", h.controller.activeServiceId())
    }

    @Test
    fun repeatedStartAndCheckpointDoNotDoubleCount() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.startSession("instagram"))
        h.time.advance(5_000)
        assertTrue(h.controller.startSession("instagram"))
        assertEquals(5_000L, h.controller.checkpoint()?.usedMilliseconds)
        assertEquals(5_000L, h.controller.checkpoint()?.usedMilliseconds)
        h.time.advance(5_000)
        h.controller.stopSession()
        assertEquals(10_000L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun stoppingSessionRecordsFinalPiece() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.startSession("instagram"))
        h.time.advance(7_500)

        val state = h.controller.stopSession()
        assertEquals(7_500L, state?.usedMilliseconds)
        assertNull(h.controller.activeServiceId())
    }

    @Test
    fun servicesKeepIndependentUsage() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.configureLimit("youtube", enabled = true, limitSeconds = 60)

        h.controller.startSession("instagram")
        h.time.advance(10_000)
        h.controller.stopSession()
        h.controller.startSession("youtube")
        h.time.advance(20_000)
        h.controller.stopSession()

        assertEquals(10_000L, h.controller.stateFor("instagram").usedMilliseconds)
        assertEquals(20_000L, h.controller.stateFor("youtube").usedMilliseconds)
    }

    @Test
    fun startingAnotherServiceStopsAndSavesPreviousOneFirst() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.configureLimit("youtube", enabled = true, limitSeconds = 60)

        h.controller.startSession("instagram")
        h.time.advance(10_000)
        assertTrue(h.controller.startSession("youtube"))
        assertEquals(10_000L, h.controller.stateFor("instagram").usedMilliseconds)
        assertEquals(0L, h.controller.stateFor("youtube").usedMilliseconds)
        assertEquals("youtube", h.controller.activeServiceId())
    }

    @Test
    fun reachingLimitStopsTheSession() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 10)
        h.controller.startSession("instagram")
        h.time.advance(10_000)

        val state = h.controller.checkpoint()
        assertTrue(state?.isLimitReached == true)
        assertEquals("2026-12-25", state?.limitReachedDayKey)
        assertNull(h.controller.activeServiceId())
        assertFalse(h.controller.startSession("instagram"))
    }

    @Test
    fun changingLimitKeepsUsageAndReevaluatesLock() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 1_800)
        h.controller.startSession("instagram")
        h.time.advance(20 * 60_000L)
        h.controller.checkpoint()

        val lowered = h.controller.configureLimit("instagram", enabled = true, limitSeconds = 15 * 60)
        assertEquals(20 * 60_000L, lowered.usedMilliseconds)
        assertTrue(lowered.isLimitReached)
        assertNull(h.controller.activeServiceId())
    }

    @Test
    fun nextLocalDayCreatesFreshUsageState() {
        val h = harness(utc("2026-12-25T23:55:00Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 1_800)
        h.controller.startSession("instagram")
        h.time.advance(10 * 60_000L)

        val nextDay = h.controller.checkpoint()
        assertEquals("2026-12-26", nextDay?.localDayKey)
        assertEquals(5 * 60_000L, nextDay?.usedMilliseconds)
    }

    @Test
    fun midnightCrossingSplitsTenMinuteSessionIntoFiveMinuteDailyPieces() {
        val h = harness(utc("2026-12-25T23:55:00Z"))
        val oldDay = UtcDayProvider().dayAt(h.time.wallTimeMillis())
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 30 * 60)
        h.controller.startSession("instagram")
        h.time.advance(10 * 60_000L)

        val current = h.controller.checkpoint()
        assertEquals("2026-12-26", current?.localDayKey)
        assertEquals(5 * 60_000L, current?.usedMilliseconds)

        val oldDayRecordWasPersisted = h.values.snapshots.any { snapshot ->
            val raw = snapshot["service.instagram"] ?: return@any false
            val record = JSONObject(raw)
            record.getString("localDayKey") == oldDay.localDayKey &&
                record.getLong("daySequence") == oldDay.daySequence &&
                record.getLong("usedMilliseconds") == 5 * 60_000L
        }
        assertTrue(oldDayRecordWasPersisted)
    }

    @Test
    fun wallClockJumpKeepsMonotonicDurationOnceInObservedNewDay() {
        val h = harness(utc("2026-12-25T23:59:58Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advanceMonotonicOnly(5_000)
        h.time.setWallTime(utc("2026-12-26T00:10:00Z"))

        val state = h.controller.checkpoint()
        assertEquals("2026-12-26", state?.localDayKey)
        assertEquals(5_000L, state?.usedMilliseconds)
    }

    @Test
    fun exactMidnightSplitRecordsThreeSecondsThenTwoSeconds() {
        val h = harness(utc("2026-12-25T23:59:57Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)

        val next = h.controller.checkpoint()
        assertEquals("2026-12-26", next?.localDayKey)
        assertEquals(2_000L, next?.usedMilliseconds)
        val oldRecord = h.values.snapshots.mapNotNull { it["service.instagram"] }
            .map(::JSONObject)
            .last { it.optString("localDayKey") == "2026-12-25" }
        assertEquals(3_000L, oldRecord.getLong("usedMilliseconds"))
    }

    @Test
    fun oldDayLimitReachedJustBeforeMidnightDoesNotLockNewDay() {
        val h = harness(utc("2026-12-25T23:59:57Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 3)
        h.controller.startSession("instagram")
        h.time.advance(5_000)

        val next = h.controller.checkpoint()
        assertEquals("2026-12-26", next?.localDayKey)
        assertEquals(2_000L, next?.usedMilliseconds)
        assertFalse(next?.isLimitReached == true)
        val oldLocked = h.values.snapshots.mapNotNull { it["service.instagram"] }
            .map(::JSONObject).any {
                it.optString("localDayKey") == "2026-12-25" &&
                    it.getLong("usedMilliseconds") >= 3_000L
            }
        assertTrue(oldLocked)
        assertEquals("instagram", h.controller.activeServiceId())
    }

    @Test
    fun failedCheckpointIsReportedThenRetryDoesNotCountSamePieceTwice() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.failNextPut = true
        try {
            h.controller.checkpoint()
            throw AssertionError("failed commit must be reported")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Could not persist"))
        }

        h.time.advance(2_000)
        h.controller.checkpoint()
        assertEquals(7_000L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun failedRetryDoesNotDiscardUsageAccumulatedAfterOriginalFailure() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.failNextPut = true
        try { h.controller.checkpoint() } catch (expected: IllegalStateException) { }

        h.time.advance(2_000)
        h.values.failNextPut = true // fail the pending-state retry itself
        try {
            h.controller.checkpoint()
            throw AssertionError("failed pending retry must be reported")
        } catch (expected: IllegalStateException) { }

        h.time.advance(3_000)
        h.controller.checkpoint()
        assertEquals(10_000L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun failedPreMidnightWriteRetriesBothDailyPiecesWithoutDoubleCounting() {
        val h = harness(utc("2026-12-25T23:59:57Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.failNextPut = true
        try {
            h.controller.checkpoint()
            throw AssertionError("failed old-day commit must be reported")
        } catch (expected: IllegalStateException) { }

        h.time.advance(1_000)
        val next = h.controller.checkpoint()
        assertEquals("2026-12-26", next?.localDayKey)
        assertEquals(3_000L, next?.usedMilliseconds)
    }

    @Test
    fun failedDayAdvancePreservesPostMidnightPieceForRetry() {
        val h = harness(utc("2026-12-25T23:59:57Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.successfulPutsBeforeFailure = 1 // old-day usage succeeds; day advance fails
        try {
            h.controller.checkpoint()
            throw AssertionError("failed day advance must be reported")
        } catch (expected: IllegalStateException) { }

        h.time.advance(1_000)
        val next = h.controller.checkpoint()
        assertEquals("2026-12-26", next?.localDayKey)
        assertEquals(3_000L, next?.usedMilliseconds)
    }

    @Test
    fun disablingLimitStopsCountingAndReenablingPreservesUsage() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.controller.configureLimit("instagram", enabled = false, limitSeconds = 60)
        h.time.advance(20_000)
        assertFalse(h.controller.startSession("instagram"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.startSession("instagram"))
        h.time.advance(2_000)
        h.controller.stopSession()
        assertEquals(7_000L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun rollbackKeepsCurrentDayAndForwardDayResetsIt() {
        val h = harness(utc("2026-12-25T23:00:00Z"))
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(10_000)
        h.controller.stopSession()
        h.time.setWallTime(utc("2026-12-24T12:00:00Z"))
        assertEquals(10_000L, h.controller.stateFor("instagram").usedMilliseconds)
        h.time.setWallTime(utc("2026-12-26T00:00:00Z"))
        assertEquals(0L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun queuedLifecycleCommandsUseOneOrderedWorkerAndEventTimeSamples() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.enqueueStartSession("instagram").get())
        h.time.advance(5_000)
        val checkpoint = h.controller.enqueueCheckpoint()
        h.time.advance(7_000) // queued worker must use the sample captured at enqueue time
        checkpoint.get()
        h.controller.enqueueStopSession().get()
        assertEquals(12_000L, h.controller.stateFor("instagram").usedMilliseconds)
        h.controller.close()
    }

    @Test
    fun concurrentQueuedStartCheckpointAndStopRemainSerialized() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.enqueueStartSession("instagram").get())
        h.time.advance(4_000)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val tasks = listOf<() -> Any>(
                { h.controller.enqueueCheckpoint().get() as Any },
                { h.controller.enqueueStartSession("instagram").get() },
                { h.controller.enqueueCheckpoint().get() as Any },
            ).map { action -> pool.submit<Any> { action() } }
            tasks.forEach { it.get() }
            val stops = (1..3).map { pool.submit { h.controller.enqueueStopSession().get() } }
            stops.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(4_000L, h.controller.stateFor("instagram").usedMilliseconds)
        assertNull(h.controller.activeServiceId())
        h.controller.close()
    }

    @Test
    fun failedQueuedStopClosesSessionAndRetryUsesFrozenStopSample() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.enqueueStartSession("instagram").get())
        h.time.advance(5_000)
        h.values.failNextPut = true

        try {
            h.controller.enqueueStopSession().get()
            throw AssertionError("failed stop must complete exceptionally")
        } catch (expected: ExecutionException) {
            assertTrue(expected.cause is UsagePersistenceException)
        }
        assertNull(h.controller.activeServiceId())

        // Time after the stop event must never belong to the closed session.
        h.time.advance(20_000)
        h.controller.enqueueStopSession().get() // retries the frozen final checkpoint
        assertNull(h.controller.activeServiceId())
        assertEquals(5_000L, h.controller.stateFor("instagram").usedMilliseconds)
        h.controller.close()
    }

    @Test
    fun enqueueStopMarksSessionClosedWhileEarlierStoreWriteIsBlocked() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        assertTrue(h.controller.enqueueStartSession("instagram").get())
        h.time.advance(5_000)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        h.values.beforeNextPut = {
            writeEntered.countDown()
            releaseWrite.await()
        }

        val checkpoint = h.controller.enqueueCheckpoint()
        writeEntered.await()
        val stop = h.controller.enqueueStopSession()
        assertNull("stop request must close the logical session immediately", h.controller.activeServiceId())
        releaseWrite.countDown()

        checkpoint.get()
        stop.get()
        assertEquals(5_000L, h.controller.stateFor("instagram").usedMilliseconds)
        h.controller.close()
    }

    @Test
    fun failedStopRetryFailureDoesNotDuplicateOrLoseItsPiece() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.failNextPut = true
        try { h.controller.stopSession() } catch (expected: UsagePersistenceException) { }
        assertNull(h.controller.activeServiceId())

        h.values.failNextPut = true // fail Store retry on the repeated stop
        try {
            h.controller.stopSession()
            throw AssertionError("failed retry must be reported")
        } catch (expected: UsagePersistenceException) { }
        h.time.advance(10_000)
        h.controller.stopSession()

        assertNull(h.controller.activeServiceId())
        assertEquals(5_000L, h.controller.stateFor("instagram").usedMilliseconds)
    }

    @Test
    fun differentServiceCanStartWhileOldServiceHasFrozenPendingStop() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.configureLimit("youtube", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.values.failNextPut = true
        try { h.controller.stopSession() } catch (expected: UsagePersistenceException) { }
        assertNull(h.controller.activeServiceId())

        assertTrue(h.controller.startSession("youtube"))
        h.time.advance(3_000)
        h.controller.stopSession()
        // A repeated stop retries Instagram's frozen checkpoint without using
        // the time spent in YouTube or the time after Instagram was stopped.
        h.controller.stopSession()
        assertEquals(5_000L, h.controller.stateFor("instagram").usedMilliseconds)
        assertEquals(3_000L, h.controller.stateFor("youtube").usedMilliseconds)
    }

    @Test
    fun persistedCheckpointRestoresUsageButNotActiveSession() {
        val h = harness()
        h.controller.configureLimit("instagram", enabled = true, limitSeconds = 60)
        h.controller.startSession("instagram")
        h.time.advance(5_000)
        h.controller.checkpoint()

        val reopened = ServiceUsageController(
            ServiceUsageStore(h.values), h.time, h.time, UtcDayProvider(),
        )
        assertNull(reopened.activeServiceId())
        assertEquals(5_000L, reopened.stateFor("instagram").usedMilliseconds)
    }

    private fun utc(iso: String): Long = Instant.parse(iso).toEpochMilli()
}
