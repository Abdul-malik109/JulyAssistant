package com.july.assistant

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Zero-fallback TTS router.
 *
 * Delegates strictly to the user's selected engine:
 *   - [TtsMode.OFFLINE_SHERPA]: in-process Sherpa-ONNX Piper VITS ([SherpaTtsEngine])
 *   - [TtsMode.CLOUD_API]: pluggable HTTPS-only BYOK Cloud TTS API ([CloudApiTtsEngine])
 *
 * The legacy Pocket TTS engine is intentionally kept out of the routing path:
 * offline voice cloning is too slow on CPU, so it is non-default and unreachable
 * from the TTS selector. Android system `TextToSpeech` is never used.
 */
object VoiceOutput {

    private val _engineStatus = MutableStateFlow("")
    val engineStatus: StateFlow<String> = _engineStatus

    @Volatile
    private var sherpaEngine: SherpaTtsEngine? = null

    @Volatile
    private var cloudEngine: CloudApiTtsEngine? = null

    private fun sherpa(context: Context): SherpaTtsEngine =
        sherpaEngine ?: synchronized(this) {
            sherpaEngine ?: SherpaTtsEngine(context.applicationContext).also { sherpaEngine = it }
        }

    private fun cloud(context: Context): CloudApiTtsEngine =
        cloudEngine ?: synchronized(this) {
            cloudEngine ?: CloudApiTtsEngine(context.applicationContext).also { cloudEngine = it }
        }

    fun activeMode(): TtsMode = TtsMode.parse(AppSettings.state.value.ttsProvider)

    fun engine(context: Context): TtsEngine = when (activeMode()) {
        TtsMode.CLOUD_API -> cloud(context)
        TtsMode.OFFLINE_SHERPA -> sherpa(context)
    }

    fun cloudApi(context: Context): CloudApiTtsEngine = cloud(context)
    fun offlineSherpa(context: Context): SherpaTtsEngine = sherpa(context)

    fun ready(context: Context, tamil: Boolean = false): Boolean = engine(context).isReady()

    fun canSpeak(context: Context, tamil: Boolean = false): Boolean = engine(context).isReady()

    fun status(context: Context): String = engine(context).statusMessage().also {
        _engineStatus.value = it
    }

    fun probe(): String {
        val s = AppSettings.state.value
        return when (activeMode()) {
            TtsMode.OFFLINE_SHERPA ->
                if (SherpaTtsEngine.hasRuntime()) "Offline Sherpa-ONNX Piper VITS (English pack ~81 MB on-demand)"
                else "Offline Sherpa-ONNX runtime not bundled"
            TtsMode.CLOUD_API -> {
                if (ApiKeys.get("tts").isBlank()) "No Cloud TTS API key saved"
                else if (s.ttsBaseUrl.isBlank()) "No Cloud TTS endpoint URL set"
                else "Cloud TTS API configured - ${s.ttsApiPreset}"
            }
        }
    }

    fun speak(
        context: Context,
        text: String,
        tamil: Boolean = false,
        onStart: () -> Unit = {},
        onDone: () -> Unit = {},
        onFailure: (String) -> Unit = {}
    ): Boolean {
        val eng = engine(context)
        if (!eng.isReady()) {
            val msg = eng.statusMessage()
            AssistantState.ttsWarning.value = msg
            onFailure(msg)
            return false
        }
        AssistantState.ttsWarning.value = null
        return eng.speak(
            text = text,
            onStart = onStart,
            onDone = onDone,
            onError = { err ->
                AssistantState.ttsWarning.value = err
                onFailure(err)
            }
        )
    }

    fun stop() {
        runCatching { sherpaEngine?.stop() }
        runCatching { cloudEngine?.stop() }
    }

    fun onTrimMemory() {
        // The loaded Sherpa OfflineTts instance is intentionally reused across turns.
    }
}
