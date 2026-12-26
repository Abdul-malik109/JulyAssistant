package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PayModeTest {

    @Test
    fun tileActionDisablesWhenAccessibilityIsOnAndOpensSettingsWhenOff() {
        assertEquals(PayModeTileAction.DISABLE_SELF, PayMode.tileAction(true))
        assertEquals(PayModeTileAction.OPEN_ACCESSIBILITY_SETTINGS, PayMode.tileAction(false))
    }

    @Test
    fun payModeTransitionsAndKeepsIntentCommandsEnabled() {
        PayMode.syncAccessibilityConnected(true)
        assertFalse(PayMode.active.value)
        assertTrue(PayMode.allowsIntentCommands())

        PayMode.markEntered()
        assertTrue(PayMode.active.value)
        // Calls, app launches, timers, and voice Q&A keep working in Pay Mode.
        assertTrue(PayMode.allowsIntentCommands())

        PayMode.syncAccessibilityConnected(true)
        assertFalse(PayMode.active.value)
    }
}
