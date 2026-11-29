package com.july.assistant

import android.content.Context

/**
 * Backwards-compatible facade over [ApiKeys] for the Groq key.
 *
 * Older versions stored the Groq key here; the underlying preference name and
 * Keystore alias are unchanged, so existing installs keep their saved key.
 */
object GroqKey {

    fun init(context: Context) {
        ApiKeys.init(context)
    }

    /** Stored key first, then the development key compiled into the APK. */
    fun get(): String {
        val stored = ApiKeys.get("groq")
        if (stored.isNotEmpty()) return stored
        return BuildConfig.GROQ_API_KEY
    }

    fun hasStored(): Boolean = ApiKeys.has("groq")

    fun hasAny(): Boolean = get().isNotEmpty()

    fun save(value: String): Boolean = ApiKeys.save("groq", value)

    fun clear(): Boolean = ApiKeys.clear("groq")

    /** "typed in July", "local.properties" or "none", for the UI. */
    fun source(): String = when {
        hasStored() -> "typed in July"
        BuildConfig.GROQ_API_KEY.isNotEmpty() -> "local.properties"
        else -> "none"
    }
}
