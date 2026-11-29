package com.july.assistant

import java.util.Locale

/**
 * Local form-filling logic.
 *
 * The LLM only ever sees field *labels* and profile *names*. Matching a label to
 * a stored value, and writing the value into the field, happens entirely on the
 * phone. Secret-looking fields are always skipped.
 */
data class FormField(
    val index: Int,
    val label: String,
    val hint: String = "",
    val filled: Boolean = false,
    val sensitive: Boolean = false
) {
    val display: String get() = label.ifBlank { hint }.ifBlank { "field ${index + 1}" }
}

object FormMatching {

    private val BLOCKED = listOf(
        "password", "passcode", "otp", "one time", "pin", "cvv", "cvc",
        "card number", "card no", "account number", "aadhaar", "pan number",
        "secret", "captcha"
    )

    fun isSensitive(label: String): Boolean {
        val l = label.lowercase(Locale.US)
        return BLOCKED.any { l.contains(it) }
    }

    /** The value this profile can supply for a field, or null. */
    fun valueFor(field: FormField, profile: Profile): String? {
        if (field.sensitive || isSensitive(field.label)) return null
        val byLabel = profile.valueFor(field.label)
        if (byLabel != null) return byLabel
        if (field.hint.isNotBlank()) return profile.valueFor(field.hint)
        return null
    }
}

/**
 * One form-filling conversation. Tracks which fields were filled and which still
 * need an answer, so July can ask one question at a time.
 */
class FormSession(val fields: List<FormField>) {

    private val pending = ArrayDeque<FormField>()
    var profile: Profile? = null
        private set
    var filledCount: Int = 0
        private set

    /** Plans the fill for [profile]; returns the fields to write right now. */
    fun plan(profile: Profile?): List<Pair<FormField, String>> {
        this.profile = profile
        pending.clear()
        val writable = mutableListOf<Pair<FormField, String>>()
        for (field in fields) {
            if (field.sensitive || FormMatching.isSensitive(field.label) || field.filled) continue
            val value = profile?.let { FormMatching.valueFor(field, it) }
            if (value != null) writable += field to value else pending.addLast(field)
        }
        filledCount = writable.size
        return writable
    }

    fun nextMissing(): FormField? = pending.removeFirstOrNull()

    fun remaining(): Int = pending.size

    val hasProfile: Boolean get() = profile != null

    val profileLabel: String get() = profile?.label ?: ""
}
