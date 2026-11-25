package com.july.assistant

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Everything the user can change from the app's home screen. */
data class Settings(
    val cloudEnabled: Boolean = true,
    val wakeWordRequired: Boolean = false,
    val allowCalls: Boolean = true,
    val speakReplies: Boolean = true,
    /** Prefer a high-quality (often network) female voice for speech. */
    val naturalVoice: Boolean = true,
    /** Use Android's speech recogniser instead of the bundled Whistle model. */
    val useSystemSpeech: Boolean = true,
    /** "en-IN", "ta-IN" or "auto" (English+Tamil language detection). */
    val speechLanguage: String = "en-IN",
    /** Exact TTS voice name chosen with the UI, or "" for automatic female pick. */
    val voiceNameEnglish: String = "",
    val voiceNameTamil: String = "",
    /** Keep spoken replies to the first sentence when they get long. */
    val briefReplies: Boolean = true,
    /** Describe what July would do without touching the phone. */
    val dryRun: Boolean = false,
    /** Words that wake July; the last word is the actual name. */
    val customWakePhrase: String = "hey july",
    /** Pause the microphone while the screen is off, to save battery. */
    val listenOnlyScreenOn: Boolean = false,
    /** False until the first-run explanation is dismissed. */
    val onboarded: Boolean = false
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
        _state.value = Settings(
            cloudEnabled = p.getBoolean("cloud_enabled", true),
            wakeWordRequired = p.getBoolean("wake_required", false),
            allowCalls = p.getBoolean("allow_calls", true),
            speakReplies = p.getBoolean("speak_replies", true),
            naturalVoice = p.getBoolean("natural_voice", true),
            useSystemSpeech = p.getBoolean("system_speech", true),
            speechLanguage = speechLanguage,
            voiceNameEnglish = p.getString("voice_name_en", "") ?: "",
            voiceNameTamil = p.getString("voice_name_ta", "") ?: "",
            briefReplies = p.getBoolean("brief_replies", true),
            dryRun = p.getBoolean("dry_run", false),
            customWakePhrase = p.getString("wake_phrase", "hey july") ?: "hey july",
            listenOnlyScreenOn = p.getBoolean("screen_on_only", false),
            onboarded = p.getBoolean("onboarded", false)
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
            .putString("speech_language", next.speechLanguage)
            .putString("voice_name_en", next.voiceNameEnglish)
            .putString("voice_name_ta", next.voiceNameTamil)
            .putBoolean("brief_replies", next.briefReplies)
            .putBoolean("dry_run", next.dryRun)
            .putString("wake_phrase", next.customWakePhrase)
            .putBoolean("screen_on_only", next.listenOnlyScreenOn)
            .putBoolean("onboarded", next.onboarded)
            .apply()
        _state.value = next
    }
}
