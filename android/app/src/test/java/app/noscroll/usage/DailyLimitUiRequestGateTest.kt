package app.noscroll.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyLimitUiRequestGateTest {
    @Test
    fun newerRequestSupersedesOnlyOlderRequestForSameService() {
        val gate = DailyLimitUiRequestGate()
        val oldInstagram = gate.begin("instagram")
        val youtube = gate.begin("youtube")
        val newInstagram = gate.begin("instagram")

        assertFalse(gate.accepts("instagram", oldInstagram))
        assertTrue(gate.accepts("instagram", newInstagram))
        assertTrue(gate.accepts("youtube", youtube))
    }

    @Test
    fun destroyedActivityRejectsEveryOutstandingCallback() {
        val gate = DailyLimitUiRequestGate()
        val instagram = gate.begin("instagram")
        val youtube = gate.begin("youtube")

        gate.destroy()

        assertFalse(gate.accepts("instagram", instagram))
        assertFalse(gate.accepts("youtube", youtube))
    }

    @Test
    fun durationPartsPreserveHoursMinutesAndSecondsWithoutOverflowingHours() {
        assertEquals(DailyLimitDurationParts(1, 1, 1), DailyLimitDurationParts.fromSeconds(3_661))
        assertEquals(DailyLimitDurationParts(0, 0, 0), DailyLimitDurationParts.fromSeconds(-10))
        assertEquals(
            DailyLimitDurationParts(Long.MAX_VALUE / 3_600, (Long.MAX_VALUE / 60) % 60, Long.MAX_VALUE % 60),
            DailyLimitDurationParts.fromSeconds(Long.MAX_VALUE),
        )
    }
}
