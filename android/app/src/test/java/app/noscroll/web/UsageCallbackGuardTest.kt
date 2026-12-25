package app.noscroll.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageCallbackGuardTest {
    @Test
    fun callbackFromOldLoadGenerationIsRejected() {
        assertFalse(PageCommitValidator.accepts(
            callbackGeneration = 4,
            currentGeneration = 5,
            callbackUrl = "https://www.instagram.com/",
            currentWebViewUrl = "https://www.instagram.com/",
            serviceId = "instagram",
        ))
    }

    @Test
    fun currentLoadGenerationAndMatchingVisibleUrlAreAccepted() {
        assertTrue(PageCommitValidator.accepts(
            callbackGeneration = 5,
            currentGeneration = 5,
            callbackUrl = "https://www.instagram.com/",
            currentWebViewUrl = "https://www.instagram.com/",
            serviceId = "instagram",
        ))
    }

    @Test
    fun differentCallbackAndCurrentUrlsAreRejected() {
        assertFalse(PageCommitValidator.accepts(
            callbackGeneration = 5,
            currentGeneration = 5,
            callbackUrl = "https://www.instagram.com/",
            currentWebViewUrl = "https://m.youtube.com/",
            serviceId = "instagram",
        ))
    }

    @Test
    fun hostMismatchIsRejected() {
        assertFalse(PageCommitValidator.accepts(
            callbackGeneration = 5,
            currentGeneration = 5,
            callbackUrl = "https://m.youtube.com/",
            currentWebViewUrl = "https://m.youtube.com/",
            serviceId = "instagram",
        ))
    }

    @Test
    fun destroyedActivityRejectsRetryAndFutureUiCallbacks() {
        assertFalse(UsageActivityCallbackGuard.accepts(
            isDestroyed = true,
            callbackRevision = 8,
            currentRevision = 8,
        ))
        assertFalse(UsageActivityCallbackGuard.accepts(
            isDestroyed = false,
            callbackRevision = 7,
            currentRevision = 8,
        ))
        assertTrue(UsageActivityCallbackGuard.accepts(
            isDestroyed = false,
            callbackRevision = 8,
            currentRevision = 8,
        ))
    }
}
