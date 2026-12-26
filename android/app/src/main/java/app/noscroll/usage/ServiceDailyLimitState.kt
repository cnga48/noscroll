package app.noscroll.usage

/**
 * A logical daily period supplied by the platform layer.
 *
 * [daySequence] advances only when the platform confirms a forward daily
 * boundary. A timezone or wall-clock change by itself must not advance it.
 * The sequence, rather than the formatted date, prevents a clock rollback from
 * reopening a limit that was already reached.
 */
data class ServiceDailyLimitDay(
    val localDayKey: String,
    val daySequence: Long,
) {
    init {
        require(localDayKey.isNotBlank()) { "localDayKey must not be blank" }
        require(daySequence >= 0) { "daySequence must not be negative" }
    }
}

/**
 * Platform-independent daily limit state for one service.
 *
 * This type does not read a clock or manage a timer. The platform supplies
 * measured duration pieces with [recordUsage] and explicit day boundaries with
 * [advanceTo]. If an active interval crosses midnight, the caller must split
 * it and submit each piece to the corresponding day's state.
 */
data class ServiceDailyLimitState(
    val serviceId: String,
    val dailyLimitEnabled: Boolean,
    val dailyLimitSeconds: Long,
    val localDayKey: String,
    val daySequence: Long,
    val usedMilliseconds: Long = 0,
    val limitReachedDayKey: String? = null,
    val warningShownDayKey: String? = null,
    val unlockedDayKey: String? = null,
) {
    init {
        require(serviceId.isNotBlank()) { "serviceId must not be blank" }
        require(localDayKey.isNotBlank()) { "localDayKey must not be blank" }
        require(daySequence >= 0) { "daySequence must not be negative" }
        require(dailyLimitSeconds >= 0) { "dailyLimitSeconds must not be negative" }
        require(usedMilliseconds >= 0) { "usedMilliseconds must not be negative" }
        require(!dailyLimitEnabled || dailyLimitSeconds > 0) {
            "an enabled daily limit must be greater than zero"
        }
        require(dailyLimitSeconds <= Long.MAX_VALUE / 1_000) {
            "dailyLimitSeconds is too large"
        }
    }

    private val limitMilliseconds: Long
        get() = dailyLimitSeconds * 1_000

    /** True once the configured threshold has been reached for the current day. */
    val isLimitReached: Boolean
        get() = dailyLimitEnabled && dailyLimitSeconds > 0 && usedMilliseconds >= limitMilliseconds

    /** True when the user explicitly lifted today's lock for this service. */
    val isUnlockedForCurrentDay: Boolean
        get() = unlockedDayKey == localDayKey

    /** True when the limit is reached and the user has not unlocked this service for today. */
    val isLocked: Boolean
        get() = isLimitReached && !isUnlockedForCurrentDay

    /** Remaining enabled-limit time; null means there is no active daily limit. */
    val remainingLimitMilliseconds: Long?
        get() = if (dailyLimitEnabled) (limitMilliseconds - usedMilliseconds).coerceAtLeast(0) else null

    /**
     * The warning is due once the remaining time reaches the smaller of five
     * minutes and half the configured limit. It is suppressed after dismissal
     * for the rest of this logical day.
     */
    val isWarningDue: Boolean
        get() {
            if (!dailyLimitEnabled || isLimitReached || warningShownDayKey == localDayKey) return false
            val remaining = limitMilliseconds - usedMilliseconds
            val warningLead = minOf(FIVE_MINUTES_MS, limitMilliseconds / 2)
            return remaining > 0 && remaining <= warningLead
        }

    /**
     * Adds a measured piece while this service's daily limit is enabled and the
     * service is not currently locked. After a same-day unlock, counting
     * continues without re-locking for the rest of this logical day.
     */
    fun recordUsage(milliseconds: Long): ServiceDailyLimitState {
        require(milliseconds >= 0) { "usage duration must not be negative" }
        if (!dailyLimitEnabled || milliseconds == 0L || isLocked) return this

        val total = if (Long.MAX_VALUE - usedMilliseconds < milliseconds) {
            Long.MAX_VALUE
        } else {
            usedMilliseconds + milliseconds
        }
        val reachedDay = if (total >= limitMilliseconds) localDayKey else null
        return copy(usedMilliseconds = total, limitReachedDayKey = reachedDay)
    }

    /**
     * Lifts today's lock for this service without changing its daily limit
     * setting, usage counter, or limit-reached marker.
     */
    fun unlockForCurrentDay(): ServiceDailyLimitState =
        if (!isLimitReached || isUnlockedForCurrentDay) this else copy(unlockedDayKey = localDayKey)

    /** Marks a due warning as dismissed/shown without changing usage. */
    fun markWarningShown(): ServiceDailyLimitState =
        if (isWarningDue) copy(warningShownDayKey = localDayKey) else this

    /**
     * Changes the limit preference while preserving today's usage. Disabling
     * clears the lock; enabling or changing the threshold recalculates it.
     */
    fun configureLimit(enabled: Boolean, limitSeconds: Long): ServiceDailyLimitState {
        require(limitSeconds >= 0) { "dailyLimitSeconds must not be negative" }
        require(!enabled || limitSeconds > 0) {
            "an enabled daily limit must be greater than zero"
        }
        require(limitSeconds <= Long.MAX_VALUE / 1_000) {
            "dailyLimitSeconds is too large"
        }

        val nextLimitMilliseconds = limitSeconds * 1_000
        val reachedDay = if (enabled && usedMilliseconds >= nextLimitMilliseconds) localDayKey else null
        return copy(
            dailyLimitEnabled = enabled,
            dailyLimitSeconds = limitSeconds,
            limitReachedDayKey = reachedDay,
        )
    }

    /**
     * Starts a new logical day only when the supplied sequence moves forward.
     * Equal or older sequences (including a timezone/date rollback) leave the
     * day key, usage, warning marker, and limit state untouched.
     */
    fun advanceTo(day: ServiceDailyLimitDay): ServiceDailyLimitState {
        if (day.daySequence <= daySequence) return this
        return copy(
            localDayKey = day.localDayKey,
            daySequence = day.daySequence,
            usedMilliseconds = 0,
            limitReachedDayKey = null,
            warningShownDayKey = null,
            unlockedDayKey = null,
        )
    }

    companion object {
        const val FIVE_MINUTES_MS = 5 * 60 * 1_000L
    }
}
