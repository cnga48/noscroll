package app.noscroll

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenCallbackCompletionGateTest {
    @Test
    fun eachCallbackIsCompletedOnlyOnce() {
        val gate = CallbackCompletionGate<Any>()
        val callback = Any()
        var completions = 0

        assertTrue(gate.completeOnce(callback) { completions += 1 })
        assertFalse(gate.completeOnce(callback) { completions += 1 })
        assertEquals(1, completions)
    }

    @Test
    fun aDifferentFullscreenCallbackCanCompleteIndependently() {
        val gate = CallbackCompletionGate<Any>()
        var completions = 0

        assertTrue(gate.completeOnce(Any()) { completions += 1 })
        assertTrue(gate.completeOnce(Any()) { completions += 1 })
        assertEquals(2, completions)
    }
}
