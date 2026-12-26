package com.july.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Pure Kotlin state machine for Payment App "Pay Mode".
 *
 * Entering Pay Mode immediately disables [JulyAccessibilityService] via
 * `disableSelf()` before opening UPI/banking apps. Standard Android Intents
 * (calls, app launches, timers) and TTS/voice Q&A remain unaffected while
 * Accessibility is OFF.
 */
enum class PayModeTileAction {
    DISABLE_SELF,
    OPEN_ACCESSIBILITY_SETTINGS
}

object PayMode {

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    /** What tapping the Quick Settings tile should do for the given Accessibility state. */
    fun tileAction(accessibilityEnabled: Boolean): PayModeTileAction =
        if (accessibilityEnabled) {
            PayModeTileAction.DISABLE_SELF
        } else {
            PayModeTileAction.OPEN_ACCESSIBILITY_SETTINGS
        }

    /** Records that the user requested Pay Mode (Accessibility turning off). */
    fun markEntered() {
        _active.value = true
    }

    /** Syncs Pay Mode whenever Accessibility connects or disconnects. */
    fun syncAccessibilityConnected(connected: Boolean) {
        if (connected) {
            _active.value = false
        }
    }

    /** Standard voice/Intent features keep working even while Pay Mode is active. */
    fun allowsIntentCommands(): Boolean = true
}
