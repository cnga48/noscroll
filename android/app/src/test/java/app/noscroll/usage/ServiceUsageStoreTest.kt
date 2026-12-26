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
        var failNextPutBeforeWrite = false
        var failNextClear = false
        var clearMutatesBeforeFailure = true
        var clearCount = 0

        override fun get(key: String): String? = records[key]

        fun snapshot(): Map<String, String> = records.toMap()

        override fun put(key: String, value: String): Boolean {
            if (failNextPutBeforeWrite) {
                failNextPutBeforeWrite = false
                return false
            }
            records[key] = value
            snapshots += records.toMap()
            if (failNextPut) { failNextPut = false; return false }
            return true
        }

        override fun clear(): Boolean {
            clearCount += 1
            if (failNextClear) {
                failNextClear = false
                if (clearMutatesBeforeFailure) records.clear()
                return false
            }
            records.clear()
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

    @Test
    fun clearWithNoPendingWritesRemovesBothServiceRecords() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        store.configureLimit("youtube", day, enabled = true, limitSeconds = 1_800)
        store.recordUsage("instagram", day, 12_000)
        store.recordUsage("youtube", day, 8_000)

        store.clearAll()

        assertTrue(values.snapshot().isEmpty())
        assertFalse(store.stateFor("instagram", day).dailyLimitEnabled)
        assertFalse(store.stateFor("youtube", day).dailyLimitEnabled)
        assertEquals(0L, store.stateFor("instagram", day).usedMilliseconds)
        assertEquals(0L, store.stateFor("youtube", day).usedMilliseconds)
    }

    @Test
    fun clearRetriesFailedWriteThenRemovesItWithoutReplayingItLater() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        values.failNextPut = true
        try {
            store.recordUsage("instagram", day, 12_000)
            throw AssertionError("failed commit must be reported")
        } catch (expected: UsagePersistenceException) {
            assertTrue(expected.attemptedUsageIsPending)
        }

        store.clearAll()
        values.failNextPut = true

        assertTrue(values.snapshot().isEmpty())
        assertFalse(store.stateFor("instagram", day).dailyLimitEnabled)
        assertTrue("cleared data must not be retried from pendingWrites", values.snapshot().isEmpty())
    }

    @Test
    fun clearIsAbortedWhenAnyPendingWriteCannotBeRetried() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        values.failNextPut = true
        try {
            store.recordUsage("instagram", day, 12_000)
            throw AssertionError("failed commit must be reported")
        } catch (expected: UsagePersistenceException) {
            assertTrue(expected.attemptedUsageIsPending)
        }
        values.failNextPut = true

        try {
            store.clearAll()
            throw AssertionError("clear must abort when retry fails")
        } catch (expected: UsagePersistenceException) {
            assertFalse(expected.attemptedUsageIsPending)
        }

        assertEquals(0, values.clearCount)
        assertTrue(values.snapshot().containsKey("service.instagram"))
    }

    @Test
    fun failedClearRestoresPreviousRecordsAndReportsFailure() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        store.configureLimit("youtube", day, enabled = true, limitSeconds = 900)
        store.recordUsage("instagram", day, 12_000)
        store.recordUsage("youtube", day, 8_000)
        val previousRecords = values.snapshot()
        values.failNextClear = true
        values.clearMutatesBeforeFailure = true

        try {
            store.clearAll()
            throw AssertionError("failed clear must be reported")
        } catch (expected: UsagePersistenceException) {
            assertFalse(expected.attemptedUsageIsPending)
        }

        assertEquals(previousRecords, values.snapshot())
        assertEquals(12_000L, store.stateFor("instagram", day).usedMilliseconds)
        assertEquals(8_000L, store.stateFor("youtube", day).usedMilliseconds)
    }

    @Test
    fun failedClearWithFailedRestoreKeepsRestoreExplicitlyPending() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 1_800)
        store.recordUsage("instagram", day, 12_000)
        values.failNextClear = true
        values.clearMutatesBeforeFailure = true
        values.failNextPut = true

        try {
            store.clearAll()
            throw AssertionError("clear and failed restore must be reported")
        } catch (expected: UsagePersistenceException) {
            assertTrue(expected.message.orEmpty().contains("restoring previous records remains pending"))
        }

        // A later Store operation retries the preserved old record, rather than
        // treating a failed clear as successful or losing the prior usage.
        assertEquals(12_000L, store.stateFor("instagram", day).usedMilliseconds)
        assertTrue(store.stateFor("instagram", day).dailyLimitEnabled)
    }

    @Test
    fun unlockForCurrentDayPersistsAcrossStoreReopenAndPreservesUsageAndLimit() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        store.recordUsage("instagram", day, 60_000)
        store.configureLimit("youtube", day, enabled = true, limitSeconds = 60)
        store.recordUsage("youtube", day, 60_000)

        val unlocked = store.unlockForCurrentDay("instagram", day)
        assertFalse(unlocked.isLocked)
        assertTrue(unlocked.isUnlockedForCurrentDay)
        assertEquals(60_000L, unlocked.usedMilliseconds)
        assertTrue(unlocked.dailyLimitEnabled)
        assertEquals(60L, unlocked.dailyLimitSeconds)

        val reopened = ServiceUsageStore(values)
        val restoredInstagram = reopened.stateFor("instagram", day)
        val restoredYoutube = reopened.stateFor("youtube", day)
        assertFalse(restoredInstagram.isLocked)
        assertTrue(restoredInstagram.isUnlockedForCurrentDay)
        assertEquals(60_000L, restoredInstagram.usedMilliseconds)
        assertTrue(restoredYoutube.isLocked)
        assertNull(restoredYoutube.unlockedDayKey)

        val afterMoreUsage = reopened.recordUsage("instagram", day, 15_000)
        assertEquals(75_000L, afterMoreUsage.usedMilliseconds)
        assertFalse(afterMoreUsage.isLocked)
    }

    @Test
    fun newDayResetsTemporaryUnlockPreferenceAndLock() {
        val store = ServiceUsageStore(MemoryValues())
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        store.recordUsage("instagram", day, 60_000)
        store.unlockForCurrentDay("instagram", day)
        store.recordUsage("instagram", day, 30_000)

        val nextDay = store.stateFor("instagram", ServiceDailyLimitDay("2026-12-26", 20_820))
        assertEquals(0L, nextDay.usedMilliseconds)
        assertNull(nextDay.limitReachedDayKey)
        assertNull(nextDay.unlockedDayKey)
        assertFalse(nextDay.isLocked)
        assertTrue(nextDay.dailyLimitEnabled)
        assertEquals(60L, nextDay.dailyLimitSeconds)
    }

    @Test
    fun preWriteFailureReportsErrorRetriesFullRecordAndDoesNotDoubleCount() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        val beforeFailure = values.get("service.instagram")
        values.failNextPutBeforeWrite = true

        try {
            store.recordUsage("instagram", day, 12_000)
            throw AssertionError("pre-write failure must be reported")
        } catch (expected: UsagePersistenceException) {
            assertTrue(expected.attemptedUsageIsPending)
            assertTrue(expected.message.orEmpty().contains("retry is pending"))
        }

        // Raw storage must remain untouched when put() fails before writing.
        assertEquals(beforeFailure, values.get("service.instagram"))

        // Next read retries the full pending record and persists it once.
        assertEquals(12_000L, store.stateFor("instagram", day).usedMilliseconds)
        val reopened = ServiceUsageStore(values)
        assertEquals(12_000L, reopened.stateFor("instagram", day).usedMilliseconds)
        assertEquals(12_000L, store.recordUsage("instagram", day, 0).usedMilliseconds)
    }

    @Test
    fun failedPreWriteRetryKeepsRecordPendingUntilNextSuccessfulRetry() {
        val values = MemoryValues()
        val store = ServiceUsageStore(values)
        store.configureLimit("instagram", day, enabled = true, limitSeconds = 60)
        val beforeFailure = values.get("service.instagram")
        values.failNextPutBeforeWrite = true

        try {
            store.recordUsage("instagram", day, 12_000)
            throw AssertionError("pre-write failure must be reported")
        } catch (expected: UsagePersistenceException) {
            assertTrue(expected.attemptedUsageIsPending)
        }

        // Retry also fails before writing; storage stays unchanged and error is reported.
        values.failNextPutBeforeWrite = true
        try {
            store.stateFor("instagram", day)
            throw AssertionError("failed retry must be reported")
        } catch (expected: UsagePersistenceException) {
            assertFalse(expected.attemptedUsageIsPending)
        }
        assertEquals(beforeFailure, values.get("service.instagram"))

        // Subsequent retry succeeds with the exact single usage amount.
        assertEquals(12_000L, store.stateFor("instagram", day).usedMilliseconds)
        assertEquals(12_000L, ServiceUsageStore(values).stateFor("instagram", day).usedMilliseconds)
    }

    @Test
    fun legacyRecordWithoutUnlockedDayKeyDecodesAsLockedWhenLimitReached() {
        val values = MemoryValues()
        values.put(
            "service.instagram",
            """{"version":1,"serviceId":"instagram","dailyLimitEnabled":true,"dailyLimitSeconds":60,"localDayKey":"2026-12-25","daySequence":20819,"usedMilliseconds":60000,"limitReachedDayKey":"2026-12-25","warningShownDayKey":null}""",
        )
        val store = ServiceUsageStore(values)
        val state = store.stateFor("instagram", day)
        assertTrue(state.isLocked)
        assertNull(state.unlockedDayKey)
    }
}
