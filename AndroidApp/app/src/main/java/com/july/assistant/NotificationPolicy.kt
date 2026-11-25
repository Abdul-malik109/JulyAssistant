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

    // Promotions often contain a 4-8 digit code ("Use code 123456 to save").
    // Those are not secrets, so they must not be swallowed by BARE_CODE.
    private val PROMO_WORDS = listOf(
        "coupon", "promo", "code", "offer", "discount", "save", "saving",
        "cashback", "reward", "voucher", "deal", "referral", "sale",
        "free", "points", "redeem", "win", "flat"
    )

    /** Joins title/body/big-text the way the listener reads them. */
    fun combine(title: String, vararg parts: String): String =
        (listOf(title) + parts.toList())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")

    // Money movement and balance messages are private even when they contain
    // no classic credential words.
    private val FINANCE_WORDS = Regex(
        "\\b(debited|credited|withdrawn|withdrawal|balance|a/c|account|" +
            "neft|imps|emi|transaction|upi|refund initiated|salary credited)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isSensitive(packageName: String?, title: String, text: String): Boolean {
        if (ActionPolicy.isSensitivePackage(packageName)) return true
        val haystack = "$title $text".replace(Regex("\\s+"), " ")
        if (SECRET_WORDS.containsMatchIn(haystack)) return true

        val trimmed = haystack.trim()
        if (trimmed.length <= 64 && BARE_CODE.matches(trimmed)) {
            val lower = trimmed.lowercase()
            if (HARMLESS_ID_WORDS.none { lower.contains(it) } &&
                PROMO_WORDS.none { lower.contains(it) }
            ) {
                return true
            }
        }
        return false
    }

    /** Stricter check for SMS, where the sender is not a package name. */
    fun isSensitiveMessage(sender: String, body: String): Boolean {
        if (isSensitive(null, sender, body)) return true
        return FINANCE_WORDS.containsMatchIn("$sender $body")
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
