package com.july.assistant

import android.content.Context

/**
 * Backwards-compatible facade over [ApiKeys] for the Groq key.
 *
 * Older versions stored the Groq key here; the underlying preference name and
 * Keystore alias are unchanged, so existing installs keep their saved key after
 * the one-time migration to the encrypted DataStore.
 */
object GroqKey {

    fun init(context: Context) {
        ApiKeys.init(context)
    }

    /** The key typed and saved in July; there is no compiled-in key. */
    fun get(): String = ApiKeys.get("groq")

    fun hasStored(): Boolean = ApiKeys.has("groq")

    fun hasAny(): Boolean = get().isNotEmpty()

    fun save(value: String): Boolean = ApiKeys.save("groq", value)

    fun clear(): Boolean = ApiKeys.clear("groq")

    /** "typed in July" or "none", for the UI. */
    fun source(): String = if (hasStored()) "typed in July" else "none"
}
