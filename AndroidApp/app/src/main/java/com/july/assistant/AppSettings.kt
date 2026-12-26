package com.july.assistant

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Everything the user can change from the app's screens. */
data class Settings(
    val cloudEnabled: Boolean = true,
    val wakeWordRequired: Boolean = false,
    val allowCalls: Boolean = true,
    val speakReplies: Boolean = true,
    /** Prefer a high-quality (often network) female voice for speech. */
    val naturalVoice: Boolean = true,
    /** Use Android's speech recogniser when Groq Whisper is unavailable. */
    val useSystemSpeech: Boolean = true,
    /** Use Groq whisper-large-v3-turbo for multilingual / Tamil / Tanglish STT. */
    val groqWhisperStt: Boolean = true,
    /** Offline English streaming Moonshine arch: "tiny-streaming" or "small-streaming". */
    val moonshineArch: String = "tiny-streaming",
    /** Use Gemini Live WebSocket for real-time voice; falls back when unavailable. */
    val liveVoice: Boolean = false,
    /** "en-IN", "ta-IN" or "auto" (English+Tamil language detection). */
    val speechLanguage: String = "en-IN",
    /** Exact TTS voice name chosen with the UI, or "" for automatic female pick. */
    val voiceNameEnglish: String = "",
    val voiceNameTamil: String = "",
    /** Keep spoken replies to the first sentence when they get long. */
    val briefReplies: Boolean = true,
    /** Ask "shall I send it?" before every message. Off keeps daily use fast. */
    val confirmBeforeSending: Boolean = false,
    /** Describe what July would do without touching the phone. */
    val dryRun: Boolean = false,
    /** Words that wake July; the last word is the actual name. */
    val customWakePhrase: String = "hey july",
    /** Pause the microphone while the screen is off, to save battery. */
    val listenOnlyScreenOn: Boolean = false,
    /** False until the first-run explanation is dismissed. */
    val onboarded: Boolean = false,

    // ---- brain ----
    /** "auto" or one of groq / gemini (OpenRouter and Cerebras are disabled). */
    val brainProvider: String = "auto",
    val openRouterModels: String = Brain.DEFAULT_OPENROUTER_MODELS.joinToString("\n"),
    val geminiModels: String = Brain.DEFAULT_GEMINI_MODELS.joinToString("\n"),
    val groqModels: String = Brain.DEFAULT_GROQ_MODELS.joinToString("\n"),
    val cerebrasModel: String = Brain.DEFAULT_CEREBRAS,
    /** Model used by the Gemini Live WebSocket (real-time voice). */
    val geminiLiveModel: String = Brain.DEFAULT_GEMINI_LIVE,
    /** Ask the Live model to think before speaking (extended thinking). */
    val geminiExtendedThinking: Boolean = false,

    // ---- universal BYOK slots (open-source friendly) ----
    /** "auto", "openai", "anthropic" or "gemini". */
    val brainFormat: String = "auto",
    /** Base URL without the final route; blank means auto-detect from the key. */
    val brainBaseUrl: String = "",
    val brainModel: String = "openai/gpt-oss-120b",
    /** Extra model ids, one per line, tried when the first is unavailable. */
    val brainFallbackModels: String = "",
    /** "moonshine" (offline English) or "groq" (multilingual / Tamil whisper-large-v3-turbo). */
    val sttProvider: String = "groq",
    val sttUseBrainKey: Boolean = true,
    val sttBaseUrl: String = "",
    val sttModel: String = "whisper-large-v3-turbo",
    /** "sherpa" (offline Sherpa-ONNX Piper VITS) or "cloud_api" (BYOK HTTPS API). */
    val ttsProvider: String = "sherpa",
    val ttsBaseUrl: String = "",
    val ttsModel: String = "",
    val ttsVoice: String = "",
    val ttsApiPreset: String = "openai_compatible",
    val ttsApiAuthHeader: String = "Authorization",
    val ttsApiFormat: String = "wav",
    val ttsApiSpeed: Float = 1.0f,
    val ttsApiExtraHeaderName: String = "",
    val ttsApiExtraHeaderValue: String = "",
    /** App used when "play <song>" does not name an app. */
    val defaultMusicApp: String = "Echo Music",

    /** Saved floating status pill position (-1 means use the default corner). */
    val pillX: Int = -1,
    val pillY: Int = -1,

    // ---- TypeSafe Jev visual / decision co-processor ----
    /** Master switch for all Jev workflows; a missing key also disables them. */
    val jevEnabled: Boolean = true,
    /** Run the Jev Score safety check before sensitive screen actions. */
    val jevSafetyGate: Boolean = true
)

object AppSettings {
    private const val FILE = "july_settings"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(Settings())
    val state: StateFlow<Settings> = _state

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        // Hindi was removed; an old saved value must not leave speech stuck on a
        // language the app no longer offers.
        val savedLanguage = p.getString("speech_language", "en-IN") ?: "en-IN"
        val speechLanguage = if (savedLanguage == "hi-IN") "auto" else savedLanguage
        val storedGemini = p.getString("gemini_models", null)
            ?: p.getString("gemini_model", "")?.takeIf { it.isNotBlank() }
        // Retired Gemini 2.x ids would make the fallback fail on a fresh phone
        // that still has the old default string saved.
        val oldGeminiIds = setOf(
            "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.0-flash"
        )
        val savedGeminiIds = storedGemini
            ?.split('\n', ',', ';')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val geminiModels = if (savedGeminiIds.isEmpty() ||
            (savedGeminiIds - oldGeminiIds).isEmpty()
        ) {
            Brain.DEFAULT_GEMINI_MODELS.joinToString("\n")
        } else {
            storedGemini!!
        }
        _state.value = Settings(
            cloudEnabled = p.getBoolean("cloud_enabled", true),
            wakeWordRequired = p.getBoolean("wake_required", false),
            allowCalls = p.getBoolean("allow_calls", true),
            speakReplies = p.getBoolean("speak_replies", true),
            naturalVoice = p.getBoolean("natural_voice", true),
            useSystemSpeech = p.getBoolean("system_speech", true),
            groqWhisperStt = p.getBoolean("groq_whisper_stt", true),
            moonshineArch = p.getString("moonshine_arch", "tiny-streaming") ?: "tiny-streaming",
            liveVoice = p.getBoolean("live_voice", false),
            speechLanguage = speechLanguage,
            voiceNameEnglish = p.getString("voice_name_en", "") ?: "",
            voiceNameTamil = p.getString("voice_name_ta", "") ?: "",
            briefReplies = p.getBoolean("brief_replies", true),
            confirmBeforeSending = p.getBoolean("confirm_before_sending", false),
            dryRun = p.getBoolean("dry_run", false),
            customWakePhrase = p.getString("wake_phrase", "hey july") ?: "hey july",
            listenOnlyScreenOn = p.getBoolean("screen_on_only", false),
            onboarded = p.getBoolean("onboarded", false),
            brainProvider = p.getString("brain_provider", "auto") ?: "auto",
            openRouterModels = p.getString("openrouter_models", null)
                ?: p.getString("openrouter_model", "")?.takeIf { it.isNotBlank() }
                ?: Brain.DEFAULT_OPENROUTER_MODELS.joinToString("\n"),
            geminiModels = geminiModels,
            groqModels = p.getString("groq_models", null)
                ?: p.getString("groq_model", "")?.takeIf { it.isNotBlank() }
                ?: Brain.DEFAULT_GROQ_MODELS.joinToString("\n"),
            cerebrasModel = p.getString("cerebras_model", Brain.DEFAULT_CEREBRAS)
                ?: Brain.DEFAULT_CEREBRAS,
            geminiLiveModel = p.getString(
                "gemini_live_model", Brain.DEFAULT_GEMINI_LIVE
            )?.takeIf { it.isNotBlank() } ?: Brain.DEFAULT_GEMINI_LIVE,
            geminiExtendedThinking = p.getBoolean("gemini_thinking", false),
            brainFormat = p.getString("brain_format", "auto") ?: "auto",
            brainBaseUrl = p.getString("brain_base_url", "") ?: "",
            brainModel = p.getString("brain_model", "openai/gpt-oss-120b")
                ?: "openai/gpt-oss-120b",
            brainFallbackModels = p.getString("brain_fallbacks", "") ?: "",
            sttProvider = p.getString("stt_provider", "groq") ?: "groq",
            sttUseBrainKey = p.getBoolean("stt_use_brain_key", true),
            sttBaseUrl = p.getString("stt_base_url", "") ?: "",
            sttModel = p.getString("stt_model", "whisper-large-v3-turbo")
                ?: "whisper-large-v3-turbo",
            ttsProvider = (p.getString("tts_provider", "sherpa") ?: "sherpa")
                .let { if (it == "pocket") "sherpa" else it },
            ttsBaseUrl = p.getString("tts_base_url", "") ?: "",
            ttsModel = p.getString("tts_model", "") ?: "",
            ttsVoice = p.getString("tts_voice", "") ?: "",
            ttsApiPreset = p.getString("tts_api_preset", "openai_compatible") ?: "openai_compatible",
            ttsApiAuthHeader = p.getString("tts_api_auth_header", "Authorization") ?: "Authorization",
            ttsApiFormat = p.getString("tts_api_format", "wav") ?: "wav",
            ttsApiSpeed = p.getFloat("tts_api_speed", 1.0f),
            ttsApiExtraHeaderName = p.getString("tts_api_extra_header_name", "") ?: "",
            ttsApiExtraHeaderValue = p.getString("tts_api_extra_header_value", "") ?: "",
            defaultMusicApp = p.getString("default_music_app", "Echo Music")
                ?: "Echo Music",
            pillX = p.getInt("pill_x", -1),
            pillY = p.getInt("pill_y", -1),
            jevEnabled = p.getBoolean("jev_enabled", true),
            jevSafetyGate = p.getBoolean("jev_safety_gate", true)
        )
    }

    fun update(transform: (Settings) -> Settings) {
        val p = prefs ?: return
        val next = transform(_state.value)
        p.edit()
            .putBoolean("cloud_enabled", next.cloudEnabled)
            .putBoolean("wake_required", next.wakeWordRequired)
            .putBoolean("allow_calls", next.allowCalls)
            .putBoolean("speak_replies", next.speakReplies)
            .putBoolean("natural_voice", next.naturalVoice)
            .putBoolean("system_speech", next.useSystemSpeech)
            .putBoolean("groq_whisper_stt", next.groqWhisperStt)
            .putString("moonshine_arch", next.moonshineArch)
            .putBoolean("live_voice", next.liveVoice)
            .putString("speech_language", next.speechLanguage)
            .putString("voice_name_en", next.voiceNameEnglish)
            .putString("voice_name_ta", next.voiceNameTamil)
            .putBoolean("brief_replies", next.briefReplies)
            .putBoolean("confirm_before_sending", next.confirmBeforeSending)
            .putBoolean("dry_run", next.dryRun)
            .putString("wake_phrase", next.customWakePhrase)
            .putBoolean("screen_on_only", next.listenOnlyScreenOn)
            .putBoolean("onboarded", next.onboarded)
            .putString("brain_provider", next.brainProvider)
            .putString("openrouter_models", next.openRouterModels)
            .putString("gemini_models", next.geminiModels)
            .putString("groq_models", next.groqModels)
            .putString("cerebras_model", next.cerebrasModel)
            .putString("gemini_live_model", next.geminiLiveModel)
            .putBoolean("gemini_thinking", next.geminiExtendedThinking)
            .putString("brain_format", next.brainFormat)
            .putString("brain_base_url", next.brainBaseUrl)
            .putString("brain_model", next.brainModel)
            .putString("brain_fallbacks", next.brainFallbackModels)
            .putString("stt_provider", next.sttProvider)
            .putBoolean("stt_use_brain_key", next.sttUseBrainKey)
            .putString("stt_base_url", next.sttBaseUrl)
            .putString("stt_model", next.sttModel)
            .putString("tts_provider", next.ttsProvider)
            .putString("tts_base_url", next.ttsBaseUrl)
            .putString("tts_model", next.ttsModel)
            .putString("tts_voice", next.ttsVoice)
            .putString("tts_api_preset", next.ttsApiPreset)
            .putString("tts_api_auth_header", next.ttsApiAuthHeader)
            .putString("tts_api_format", next.ttsApiFormat)
            .putFloat("tts_api_speed", next.ttsApiSpeed)
            .putString("tts_api_extra_header_name", next.ttsApiExtraHeaderName)
            .putString("tts_api_extra_header_value", next.ttsApiExtraHeaderValue)
            .putString("default_music_app", next.defaultMusicApp)
            .putInt("pill_x", next.pillX)
            .putInt("pill_y", next.pillY)
            .putBoolean("jev_enabled", next.jevEnabled)
            .putBoolean("jev_safety_gate", next.jevSafetyGate)
            .apply()
        _state.value = next
    }
}
