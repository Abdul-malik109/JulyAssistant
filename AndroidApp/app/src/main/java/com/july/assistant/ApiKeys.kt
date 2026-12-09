package com.july.assistant

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * One encrypted store for every provider secret.
 *
 * Keys are typed into July and encrypted with a per-provider Android Keystore
 * alias. Nothing is uploaded; the app only attaches the key to that provider's
 * own HTTPS request. The Groq entry keeps its original preference name and alias
 * so keys saved by older versions keep working.
 */
object ApiKeys {

    data class Spec(
        val id: String,
        val label: String,
        val pref: String,
        val alias: String,
        val hint: String
    )

    val ALL: List<Spec> = listOf(
        Spec("brain", "Brain / LLM key", "brain_api_key", "july_brain_key", "sk-…"),
        Spec("stt", "Speech-to-text key", "stt_api_key", "july_stt_key", "sk-…"),
        Spec("tts", "Text-to-speech key", "tts_api_key", "july_tts_key", "sk-…"),
        Spec("jev", "TypeSafe Jev key", "jev_api_key", "july_jev_key", "ts_…"),
        Spec("gemini", "Google Gemini", "gemini_api_key", "july_gemini_key", "AIza…"),
        Spec("groq", "Groq", "groq_api_key", "july_groq_key", "gsk_…")
    )

    private const val FILE = "july_secrets"
    private const val TAG = "JulyApiKeys"

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
    }

    fun spec(id: String): Spec? = ALL.firstOrNull { it.id == id }

    fun get(id: String): String {
        val s = spec(id) ?: return ""
        val payload = prefs?.getString(s.pref, "") ?: ""
        if (payload.isEmpty()) return ""
        return runCatching { SecretBox.decrypt(s.alias, payload) }
            .onFailure { Log.w(TAG, "Stored $id key could not be read; ignoring it", it) }
            .getOrDefault("")
    }

    fun has(id: String): Boolean = get(id).isNotEmpty()

    fun save(id: String, value: String): Boolean {
        val s = spec(id) ?: return false
        val store = prefs ?: return false
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return clear(id)
        return runCatching {
            val payload = SecretBox.encrypt(s.alias, trimmed)
            store.edit().putString(s.pref, payload).commit()
        }.onFailure { Log.w(TAG, "Could not store the $id key", it) }.isSuccess
    }

    fun clear(id: String): Boolean {
        val s = spec(id) ?: return false
        val store = prefs ?: return false
        SecretBox.deleteKey(s.alias)
        return store.edit().remove(s.pref).commit()
    }

    /** "typed in July", the compiled development key, or "none". */
    fun source(id: String): String = when {
        has(id) -> "saved on this phone"
        id == "groq" && BuildConfig.GROQ_API_KEY.isNotEmpty() -> "built into this build"
        else -> "none"
    }
}
