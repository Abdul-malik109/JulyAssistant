package com.july.assistant

/**
 * The single place where "may July do this?" is decided.
 *
 * Nothing in the LLM prompt is trusted. Every tool call is classified here before
 * it reaches the accessibility service, and the accessibility service re-checks
 * the dangerous cases (password fields, dangerous labels) at execution time.
 */
enum class Risk {
    AUTO,      // do it
    CONFIRM,   // ask the user first
    BLOCK;     // never do it

    /** Returns the stricter of the two risks. */
    fun atLeast(other: Risk): Risk = if (ordinal >= other.ordinal) this else other
}

data class Decision(val risk: Risk, val reason: String)

object ActionPolicy {

    // Apps where July must never interact with the UI at all.
    private val SENSITIVE_PACKAGES = setOf(
        "com.google.android.apps.nbu.paisa.user",   // Google Pay
        "com.google.android.apps.walletnfcrel",     // Google Wallet
        "com.phonepe.app",
        "net.one97.paytm",
        "com.samsung.android.spay",
        "com.samsung.android.spayfw",
        "com.paypal.android.p2pmobile",
        "in.org.npci.upiapp",                       // BHIM
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.dreamplug.androidapp",                 // CRED
        "com.razorpay.payments.app",
        "com.stripe.android.dashboard"
    )

    private val SENSITIVE_PACKAGE_PARTS = listOf(
        "bank", "paytm", "phonepe", "bhim", "upi", "wallet", "spay",
        "razorpay", "stripe", "paypal", "cred", "finance", "broker",
        "trading", "zerodha", "groww", "kuvera", "mutualfund"
    )

    private val SENSITIVE_APP_NAMES = setOf(
        "google pay", "gpay", "phonepe", "paytm", "bhim", "upi", "cred",
        "samsung pay", "paypal", "amazon pay", "mobikwik", "freecharge",
        "zerodha", "groww", "kuvera", "net banking", "banking"
    )

    // Text that means the current screen is a payment / credential screen.
    private val STRONG_SCREEN_PHRASES = listOf(
        "enter upi pin", "enter your upi pin", "enter otp", "enter the otp",
        "enter pin", "enter your pin", "card number", "cvv", "net banking",
        "confirm payment", "make payment", "payment successful", "transfer money",
        "send money", "add beneficiary", "scan any qr", "scan qr", "upi id",
        "amount to pay", "pay using", "choose payment method", "ifsc",
        "verification code", "security code", "one time password", "passcode",
        "m-pin", "mpin", "transaction password", "confirm password",
        "current password", "new password", "card details", "expiry date",
        "valid thru", "aadhaar number", "pan number"
    )

    // Labels July must never tap.
    private val BLOCKED_CLICK_TARGETS = setOf(
        "pay", "pay now", "confirm payment", "make payment", "place order",
        "buy now", "checkout", "send money", "transfer", "transfer money",
        "withdraw", "invest", "subscribe", "add beneficiary", "scan qr",
        "scan any qr", "net banking", "upi pin"
    )

    private val BLOCKED_CLICK_PREFIXES = listOf(
        "pay ₹", "pay $", "pay rs", "pay inr", "transfer ₹", "send ₹", "send money to"
    )

    // Destructive things: allowed only after an explicit yes.
    private val CONFIRM_CLICK_TARGETS = setOf(
        "delete", "delete chat", "delete conversation", "remove", "uninstall",
        "clear data", "clear storage", "reset", "factory reset", "logout",
        "log out", "sign out", "disable", "block", "report", "format", "erase",
        "deactivate", "turn off", "install", "update now", "allow", "grant",
        "enable", "pair", "confirm", "authorize", "authorise", "approve",
        "complete payment", "proceed to pay", "continue to payment"
    )

    fun isSensitivePackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        if (p in SENSITIVE_PACKAGES) return true
        return SENSITIVE_PACKAGE_PARTS.any { p.contains(it) }
    }

    fun isSensitiveAppName(name: String): Boolean {
        val n = name.lowercase().trim()
        if (n.isEmpty()) return false
        if (n in SENSITIVE_APP_NAMES) return true
        return SENSITIVE_APP_NAMES.any { n.contains(it) }
    }

    /** True when the visible screen clearly shows payment or credential fields. */
    fun screenIsSensitive(packageName: String?, texts: List<String>): Boolean {
        if (isSensitivePackage(packageName)) return true
        val haystack = texts.joinToString(" ").lowercase()
        if (haystack.isBlank()) return false
        if (haystack.contains("enter upi pin") || haystack.contains("enter otp") ||
            haystack.contains("enter your pin") || haystack.contains("enter pin") ||
            haystack.contains("cvv") || haystack.contains("card number") ||
            haystack.contains("passcode") || haystack.contains("verification code") ||
            haystack.contains("security code") || haystack.contains("m-pin") ||
            haystack.contains("mpin") || haystack.contains("confirm password")
        ) return true
        return STRONG_SCREEN_PHRASES.count { haystack.contains(it) } >= 2
    }

    /** Cheap check used inside the accessibility service on every tap. */
    fun isBlockedClickTarget(target: String): Boolean {
        val t = target.lowercase().trim()
        if (t in BLOCKED_CLICK_TARGETS) return true
        return BLOCKED_CLICK_PREFIXES.any { t.startsWith(it) }
    }

    fun classifyOpenApp(appName: String, packageName: String?): Decision {
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "I don't open payment or banking apps.")
        }
        if (isSensitiveAppName(appName)) {
            return Decision(Risk.BLOCK, "I don't open payment or banking apps.")
        }
        return Decision(Risk.AUTO, "")
    }

    fun classifyClick(packageName: String?, target: String, screenTexts: List<String>): Decision {
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "This looks like a payment or banking app, so I won't tap anything here.")
        }
        if (screenIsSensitive(packageName, screenTexts)) {
            return Decision(Risk.BLOCK, "This screen looks like a payment or password screen.")
        }
        val t = target.lowercase().trim()
        if (isBlockedClickTarget(t)) {
            return Decision(Risk.BLOCK, "That button can move money or complete a payment.")
        }
        if (t in CONFIRM_CLICK_TARGETS) {
            return Decision(Risk.CONFIRM, "That looks destructive, so I need your confirmation.")
        }
        return Decision(Risk.AUTO, "")
    }

    fun classifyType(packageName: String?, focusedFieldIsPassword: Boolean, screenTexts: List<String>): Decision {
        if (focusedFieldIsPassword) {
            return Decision(Risk.BLOCK, "I never type into password, PIN or OTP fields.")
        }
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "I don't type inside payment or banking apps.")
        }
        if (screenIsSensitive(packageName, screenTexts)) {
            return Decision(Risk.BLOCK, "This screen looks like it is asking for payment or login details.")
        }
        return Decision(Risk.AUTO, "")
    }
}
