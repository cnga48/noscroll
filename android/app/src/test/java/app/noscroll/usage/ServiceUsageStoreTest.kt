package app.noscroll.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceUsageStoreTest {

    private class MemoryValues(
        private val records: MutableMap<String, String> = mutableMapOf(),
    ) : UsagePreferenceValues {
        val snapshots = mutableListOf<Map<String, String>>()
        var failNextPut = false

        override fun get(key: String): String? = records[key]

        override fun put(key: String, value: String): Boolean {
            records[key] = value
            snapshots += records.toMap()
            if (failNextPut) { failNextPut = false; return false }
            return true
        }
    }

    private val day = ServiceDailyLimitDay("2026-12-25", 20_819)

    @Test
    fun instagramAndYoutubePreferencesAndUsageAreIndependent() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)

        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        store.configureLimit("youtube", day, enabled = false, limitSeconds = 900)
        store.recordUsage("instagram", day, 120_000)

        val instagram = store.stateFor("instagram", day)
        val youtube = store.stateFor("youtube", day)
        assertTrue(instagram.dailyLimitEnabled)
        assertEquals(1_800L, instagram.dailyLimitSeconds)
        assertEquals(120_000L, instagram.usedMilliseconds)
        assertFalse(youtube.dailyLimitEnabled)
        assertEquals(900L, youtube.dailyLimitSeconds)
        assertEquals(0L, youtube.usedMilliseconds)
    }

    @Test
    fun reopeningStoreRestoresSameDayPreferencesAndUsage() {
        val values = MemoryValues()
        val firstProcess = ServiceUsageStore(values)
        firstProcess.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        firstProcess.recordUsage("instagram", day, 300_000)

        val reopenedStore = ServiceUsageStore(values)
        val restored = reopenedStore.stateFor("instagram", day)
        assertTrue(restored.dailyLimitEnabled)
        assertEquals(1_800L, restored.dailyLimitSeconds)
        assertEquals(300_000L, restored.usedMilliseconds)
    }

    @Test
    fun newDayResetsDailyFieldsButKeepsLimitPreference() {
        val store = ServiceUsageStore(MemoryValues())
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        store.recordUsage("instagram", day, 30_000)
        store.recordUsage("instagram", day, 30_000)
        assertTrue(store.stateFor("instagram", day).isLimitReached)

        val nextDay = store.stateFor("instagram", ServiceDailyLimitDay("2026-12-26", 20_820))
        assertEquals(0L, nextDay.usedMilliseconds)
        assertNull(nextDay.limitReachedDayKey)
        assertNull(nextDay.warningShownDayKey)
        assertTrue(nextDay.dailyLimitEnabled)
        assertEquals(60L, nextDay.dailyLimitSeconds)
        assertFalse(nextDay.isLimitReached)
    }

    @Test
    fun backwardOrSameDaySequenceDoesNotClearUsageOrLimit() {
        val store = ServiceUsageStore(MemoryValues())
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        store.recordUsage("instagram", day, 60_000)

        val backwards = store.stateFor("instagram", ServiceDailyLimitDay("2026-12-24", 20_818))
        val sameSequence = store.stateFor("instagram", ServiceDailyLimitDay("2026-12-26", 20_819))
        assertEquals("2026-12-25", backwards.localDayKey)
        assertEquals(60_000L, sameSequence.usedMilliseconds)
        assertTrue(sameSequence.isLimitReached)
    }

    @Test
    fun failedCommitIsVisibleAndPendingValueCanBeRetriedWithoutLosingState() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        values.failNextPut = true

        try {
            store.recordUsage("instagram", day, 12_000)
            throw AssertionError("failed commit must be reported")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("retry is pending"))
        }

        // The next read must first retry the exact serialized checkpoint.
        assertEquals(12_000L, store.stateFor("instagram", day).usedMilliseconds)
        assertEquals(12_000L, store.recordUsage("instagram", day, 0).usedMilliseconds)
    }
}
