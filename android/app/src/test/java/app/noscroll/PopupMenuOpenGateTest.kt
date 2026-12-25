package app.noscroll

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupMenuOpenGateTest {
    @Test
    fun secondRequestIsIgnoredUntilCurrentMenuDismisses() {
        val gate = PopupMenuOpenGate()

        assertTrue(gate.tryOpen(activityValid = true, requestRevision = 3, currentRevision = 3))
        assertFalse(gate.tryOpen(activityValid = true, requestRevision = 3, currentRevision = 3))

        gate.onDismiss()
        assertTrue(gate.tryOpen(activityValid = true, requestRevision = 3, currentRevision = 3))
    }

    @Test
    fun invalidActivityAndStaleRequestCannotOpenMenu() {
        val gate = PopupMenuOpenGate()

        assertFalse(gate.tryOpen(activityValid = false, requestRevision = 3, currentRevision = 3))
        assertFalse(gate.tryOpen(activityValid = true, requestRevision = 2, currentRevision = 3))
        assertTrue(gate.tryOpen(activityValid = true, requestRevision = 3, currentRevision = 3))
    }
}
