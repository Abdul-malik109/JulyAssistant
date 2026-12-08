package com.july.assistant

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Live state shared between the foreground service and the Compose UI.
 * Everything here is process-local and safe to observe from the UI thread.
 */
object AssistantState {
    val serviceRunning = MutableStateFlow(false)
    /** True while July may listen or act; false once shutdown begins. */
    val running = MutableStateFlow(false)
    val modelsReady = MutableStateFlow(false)
    val accessibilityConnected = MutableStateFlow(false)

    val lastHeard = MutableStateFlow("")
    val lastAction = MutableStateFlow("")
    val status = MutableStateFlow("Stopped")
    val error = MutableStateFlow<String?>(null)

    /** True only between "speech started" and "result/error" from the mic. */
    val hearing = MutableStateFlow(false)

    /** Normalised microphone loudness 0..1 for the Aurora visualizer. */
    val audioLevel = MutableStateFlow(0f)

    /**
     * What July is doing right now, for the floating status pill:
     * "idle", "listening", "thinking", "speaking" or "confirm".
     */
    val activity = MutableStateFlow("idle")

    /** Incremented when the pill is tapped; the service stops itself. */
    val stopRequested = MutableStateFlow(0L)

    /** Human-readable note when the requested TTS language/voice is missing. */
    val ttsWarning = MutableStateFlow<String?>(null)

    /** Voice currently selected, for the settings card. */
    val ttsVoice = MutableStateFlow("")
}
