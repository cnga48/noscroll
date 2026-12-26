package app.noscroll.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceDailyLimitStateTest {

    private fun state(
        service: String = "instagram",
        enabled: Boolean = true,
        limitSeconds: Long = 30 * 60,
        dayKey: String = "2026-12-25",
        sequence: Long = 1,
    ) = ServiceDailyLimitState(
        serviceId = service,
        dailyLimitEnabled = enabled,
        dailyLimitSeconds = limitSeconds,
        localDayKey = dayKey,
        daySequence = sequence,
    )

    @Test
    fun disabledLimitDoesNotAccumulateUsage() {
        val initial = state(enabled = false)
        assertEquals(initial, initial.recordUsage(60_000))
        assertFalse(initial.isLimitReached)
    }

    @Test
    fun warnsFiveMinutesBeforeLongLimitAndOnlyOncePerDay() {
        val atWarningThreshold = state().recordUsage(25 * 60_000L)
        assertTrue(atWarningThreshold.isWarningDue)

        val dismissed = atWarningThreshold.markWarningShown()
        assertFalse(dismissed.isWarningDue)
        assertEquals(atWarningThreshold.usedMilliseconds, dismissed.usedMilliseconds)
        assertEquals(25 * 60_000L + 1_000, dismissed.recordUsage(1_000).usedMilliseconds)
    }

    @Test
    fun shortLimitWarnsNoEarlierThanHalfTheLimit() {
        val limit = state(limitSeconds = 8 * 60)
        assertFalse(limit.recordUsage(3 * 60_000L).isWarningDue)
        assertTrue(limit.recordUsage(4 * 60_000L).isWarningDue)
    }

    @Test
    fun reachingLimitLocksOnlyThisServiceAndUsageStopsAfterLock() {
        val reached = state().recordUsage(30 * 60_000L)
        assertTrue(reached.isLimitReached)
        assertEquals("2026-12-25", reached.limitReachedDayKey)
        assertEquals(reached, reached.recordUsage(60_000))
    }

    @Test
    fun changingLimitPreservesUsageAndReevaluatesLock() {
        val twentyMinutesUsed = state().recordUsage(20 * 60_000L)
        val lowered = twentyMinutesUsed.configureLimit(true, 15 * 60)
        assertEquals(twentyMinutesUsed.usedMilliseconds, lowered.usedMilliseconds)
        assertTrue(lowered.isLimitReached)

        val raised = lowered.configureLimit(true, 30 * 60)
        assertEquals(twentyMinutesUsed.usedMilliseconds, raised.usedMilliseconds)
        assertFalse(raised.isLimitReached)
    }

    @Test
    fun disablingAndReenablingLimitPreservesSameDayUsage() {
        val twentyMinutesUsed = state().recordUsage(20 * 60_000L)
        val disabled = twentyMinutesUsed.configureLimit(false, 30 * 60)
        assertEquals(twentyMinutesUsed.usedMilliseconds, disabled.usedMilliseconds)
        assertFalse(disabled.isLimitReached)
        assertEquals(disabled, disabled.recordUsage(60_000))

        val reenabled = disabled.configureLimit(true, 15 * 60)
        assertEquals(twentyMinutesUsed.usedMilliseconds, reenabled.usedMilliseconds)
        assertTrue(reenabled.isLimitReached)
    }

    @Test
    fun midnightSplitKeepsFiveMinutesInEachDailyState() {
        val beforeMidnight = state().recordUsage(5 * 60_000L)
        assertEquals(5 * 60_000L, beforeMidnight.usedMilliseconds)

        val afterMidnight = beforeMidnight
            .advanceTo(ServiceDailyLimitDay("2026-12-26", 2))
            .recordUsage(5 * 60_000L)
        assertEquals("2026-12-26", afterMidnight.localDayKey)
        assertEquals(5 * 60_000L, afterMidnight.usedMilliseconds)
        assertEquals(5 * 60_000L, beforeMidnight.usedMilliseconds)
    }

    @Test
    fun advancingDayResetsUsageWarningAndLockButKeepsLimitPreference() {
        val reachedAndDismissed = state(limitSeconds = 60)
            .recordUsage(30_000)
            .markWarningShown()
            .recordUsage(30_000)
        assertTrue(reachedAndDismissed.isLimitReached)

        val next = reachedAndDismissed.advanceTo(ServiceDailyLimitDay("2026-12-26", 2))
        assertEquals(0, next.usedMilliseconds)
        assertEquals(null, next.limitReachedDayKey)
        assertEquals(null, next.warningShownDayKey)
        assertTrue(next.dailyLimitEnabled)
        assertEquals(60L, next.dailyLimitSeconds)
        assertFalse(next.isLimitReached)
    }

    @Test
    fun olderOrSameDaySequenceCannotResetUsageOrReopenLock() {
        val reached = state(limitSeconds = 60, sequence = 10)
            .recordUsage(60_000)

        val rolledBack = reached.advanceTo(ServiceDailyLimitDay("2026-12-24", 9))
        val timezoneOrClockChanged = rolledBack.advanceTo(ServiceDailyLimitDay("2026-12-26", 10))

        assertEquals(reached, rolledBack)
        assertEquals(reached, timezoneOrClockChanged)
        assertTrue(timezoneOrClockChanged.isLimitReached)
    }

    @Test
    fun servicesKeepIndependentUsageAndWarningState() {
        val instagram = state().recordUsage(25 * 60_000L).markWarningShown()
        val youtube = state(service = "youtube").recordUsage(10 * 60_000L)

        assertEquals(25 * 60_000L, instagram.usedMilliseconds)
        assertEquals(10 * 60_000L, youtube.usedMilliseconds)
        assertFalse(instagram.isWarningDue)
        assertFalse(youtube.isWarningDue)
        assertEquals(null, youtube.warningShownDayKey)
    }

    @Test
    fun unlockingForCurrentDayKeepsLimitAndUsageAndContinuesCountingWithoutRelocking() {
        val reached = state(limitSeconds = 60).recordUsage(60_000L)
        assertTrue(reached.isLimitReached)
        assertTrue(reached.isLocked)
        assertFalse(reached.isUnlockedForCurrentDay)

        val unlocked = reached.unlockForCurrentDay()
        assertTrue(unlocked.isLimitReached)
        assertTrue(unlocked.isUnlockedForCurrentDay)
        assertFalse(unlocked.isLocked)
        assertTrue(unlocked.dailyLimitEnabled)
        assertEquals(60L, unlocked.dailyLimitSeconds)
        assertEquals(60_000L, unlocked.usedMilliseconds)
        assertEquals("2026-12-25", unlocked.limitReachedDayKey)
        assertEquals("2026-12-25", unlocked.unlockedDayKey)

        val continued = unlocked.recordUsage(15_000L)
        assertEquals(75_000L, continued.usedMilliseconds)
        assertTrue(continued.isLimitReached)
        assertTrue(continued.isUnlockedForCurrentDay)
        assertFalse(continued.isLocked)
    }

    @Test
    fun unlockDoesNothingBeforeLimitIsReached() {
        val partial = state(limitSeconds = 60).recordUsage(30_000L)
        assertEquals(partial, partial.unlockForCurrentDay())
        assertEquals(null, partial.unlockForCurrentDay().unlockedDayKey)
    }

    @Test
    fun advancingDayClearsTemporaryUnlockAlongWithUsageAndLock() {
        val unlocked = state(limitSeconds = 60)
            .recordUsage(60_000L)
            .unlockForCurrentDay()
            .recordUsage(20_000L)

        val nextDay = unlocked.advanceTo(ServiceDailyLimitDay("2026-12-26", 2))
        assertEquals(0L, nextDay.usedMilliseconds)
        assertEquals(null, nextDay.limitReachedDayKey)
        assertEquals(null, nextDay.warningShownDayKey)
        assertEquals(null, nextDay.unlockedDayKey)
        assertTrue(nextDay.dailyLimitEnabled)
        assertEquals(60L, nextDay.dailyLimitSeconds)
        assertFalse(nextDay.isLimitReached)
        assertFalse(nextDay.isUnlockedForCurrentDay)
        assertFalse(nextDay.isLocked)
    }

    @Test
    fun unlockingOneServiceDoesNotUnlockAnother() {
        val instagram = state(service = "instagram", limitSeconds = 60)
            .recordUsage(60_000L)
            .unlockForCurrentDay()
        val youtube = state(service = "youtube", limitSeconds = 60)
            .recordUsage(60_000L)

        assertFalse(instagram.isLocked)
        assertTrue(youtube.isLocked)
        assertEquals(null, youtube.unlockedDayKey)
    }
}
