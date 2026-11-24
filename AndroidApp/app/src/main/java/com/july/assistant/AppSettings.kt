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
    val speakReplies: Boolean = true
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
        _state.value = Settings(
            cloudEnabled = p.getBoolean("cloud_enabled", true),
            wakeWordRequired = p.getBoolean("wake_required", false),
            allowCalls = p.getBoolean("allow_calls", true),
            speakReplies = p.getBoolean("speak_replies", true)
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
            .apply()
        _state.value = next
    }
}
