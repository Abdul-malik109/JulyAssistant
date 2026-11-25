package com.july.assistant

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Live state shared between the foreground service and the Compose UI.
 * Everything here is process-local and safe to observe from the UI thread.
 */
object AssistantState {
    val serviceRunning = MutableStateFlow(false)
    val modelsReady = MutableStateFlow(false)
    val accessibilityConnected = MutableStateFlow(false)

    val lastHeard = MutableStateFlow("")
    val lastAction = MutableStateFlow("")
    val status = MutableStateFlow("Stopped")
    val error = MutableStateFlow<String?>(null)

    /** True only between "speech started" and "result/error" from the mic. */
    val hearing = MutableStateFlow(false)

    /** Human-readable note when the requested TTS language/voice is missing. */
    val ttsWarning = MutableStateFlow<String?>(null)

    /** Voice currently selected, for the settings card. */
    val ttsVoice = MutableStateFlow("")
}
