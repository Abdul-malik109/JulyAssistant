package com.july.assistant

/**
 * Decides which notifications July is allowed to read aloud.
 *
 * Notifications are the easiest place for one-time codes and bank alerts to
 * leak, so July refuses anything that looks like a credential, and anything
 * from a payment/banking app. The rules are pure functions so they can be
 * unit-tested without Android.
 */
object NotificationPolicy {

    // Whole words only: "pin" must not match "shopping" or "spinning".
    private val SECRET_WORDS = Regex(
        "\\b(otp|one[- ]time password|verification code|security code|password|" +
            "passcode|pin|mpin|m-pin|cvv|cvv2|card number|aadhaar|ifsc|" +
            "transaction password|net ?banking)\\b",
        RegexOption.IGNORE_CASE
    )

    // A short message that is mostly a 4-8 digit number is probably a code.
    private val BARE_CODE = Regex("^[^0-9]{0,24}\\b\\d{4,8}\\b[^0-9]{0,12}$")

    private val HARMLESS_ID_WORDS = listOf(
        "order", "invoice", "delivered", "shipped", "out for delivery",
        "booking", "ticket", "refund", "arriving", "arrived"
    )

    fun isSensitive(packageName: String?, title: String, text: String): Boolean {
        if (ActionPolicy.isSensitivePackage(packageName)) return true
        val haystack = "$title $text"
        if (SECRET_WORDS.containsMatchIn(haystack)) return true

        val trimmed = text.trim()
        if (trimmed.length <= 48 && BARE_CODE.matches(trimmed)) {
            val lower = trimmed.lowercase()
            if (HARMLESS_ID_WORDS.none { lower.contains(it) }) return true
        }
        return false
    }

    /** Collapses whitespace and caps the length so speech stays short. */
    fun clean(text: String): String =
        text.replace(Regex("\\s+"), " ").trim().take(160)

    fun summary(appName: String, title: String, text: String): String {
        val body = clean(text).ifEmpty { clean(title) }
        val who = clean(appName).ifEmpty { "An app" }
        return if (body.isEmpty()) who else "$who: $body"
    }
}
