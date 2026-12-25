package app.noscroll.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceUsageRuntimeTest {
    @Test
    fun ownerReturnsOneInstanceAcrossActivityLikeRecreation() {
        var creations = 0
        val expected = Any()
        val owner = SingleInstanceOwner { creations += 1; expected }

        val firstActivityController = owner.get()
        val recreatedActivityController = owner.get()

        assertSame(expected, firstActivityController)
        assertSame(firstActivityController, recreatedActivityController)
        assertEquals(1, creations)
    }

    @Test
    fun eligibilityRequiresResumedCommittedVisibleWebViewAndMatchingHost() {
        assertTrue(ServiceUsageEligibility.canStart(
            "instagram", "www.instagram.com", true, true, true,
        ))
        assertTrue(ServiceUsageEligibility.canStart(
            "youtube", "m.youtube.com", true, true, true,
        ))
        assertFalse(ServiceUsageEligibility.canStart(
            "instagram", "www.instagram.com", false, true, true,
        ))
        assertFalse(ServiceUsageEligibility.canStart(
            "instagram", "www.instagram.com", true, false, true,
        ))
        assertFalse(ServiceUsageEligibility.canStart(
            "instagram", "www.instagram.com", true, true, false,
        ))
        assertFalse(ServiceUsageEligibility.canStart(
            "instagram", "m.youtube.com", true, true, true,
        ))
    }
}
