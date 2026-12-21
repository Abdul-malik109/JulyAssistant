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
    // Kept in code (not only in the asset) so unit tests need no Context.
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
        "com.stripe.android.dashboard",
        "com.zerodhatech.kite",
        "com.groww.in"
    )

    // Substrings that make a package name sensitive. These are deliberately
    // narrow: a false positive is annoying, a false negative can move money.
    private val SENSITIVE_PACKAGE_PARTS = listOf(
        "bank", "paytm", "phonepe", "bhim", "upi", "wallet", "spay",
        "razorpay", "stripe", "paypal", "cred", "finance", "broker",
        "trading", "zerodha", "groww", "kuvera", "mutualfund", "broking",
        "securities", "netbanking", "ibanking", "mobilebank"
    )

    private val SENSITIVE_APP_NAMES = setOf(
        "google pay", "gpay", "phonepe", "paytm", "bhim", "upi", "cred",
        "samsung pay", "paypal", "amazon pay", "mobikwik", "freecharge",
        "zerodha", "groww", "kuvera", "net banking", "banking", "kotak",
        "hdfc", "icici", "sbi", "axis", "idfc", "yes bank", "paytm money",
        "upstox", "angel one", "sharekhan", "jupiter", "fi money"
    )

    /**
     * Chat apps legitimately contain phrases like "send money" and "upi id"
     * in ordinary conversation. The two-phrase screen heuristic must not block
     * a normal tap on a contact there, or the assistant becomes useless in
     * WhatsApp. The hard secret-entry checks still run first.
     */
    private val MESSAGING_PACKAGES = setOf(
        "com.whatsapp", "com.whatsapp.w4b",
        "org.telegram.messenger", "org.telegram.plus",
        "com.google.android.apps.messaging", "com.android.mms",
        "com.samsung.android.messaging", "com.instagram.android",
        "com.facebook.orca", "com.snapchat.android", "com.discord",
        "com.microsoft.teams", "com.slack", "com.viber.voip",
        "com.google.android.apps.messaging"
    )

    fun isChatApp(packageName: String?): Boolean {
        val p = packageName?.lowercase() ?: return false
        return p in MESSAGING_PACKAGES
    }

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
        "valid thru", "aadhaar number", "pan number", "card pin",
        "atm pin", "cvv2", "valid from"
    )

    // Screen text that, together with a password field or a digit keypad,
    // means the screen is asking for a secret.
    private val SECRET_ENTRY_PHRASES = listOf(
        "enter pin", "enter your pin", "enter passcode", "enter password",
        "enter your password", "enter m-pin", "enter mpin", "enter otp",
        "verify otp", "enter the otp", "enter 4-digit", "enter 6-digit",
        "enter 4 digit", "enter 6 digit", "4-digit pin", "6-digit pin",
        "app lock", "unlock with pin", "unlock with password", "security code",
        "verification code", "confirm your pin", "confirm password"
    )

    // Labels July must never tap.
    private val BLOCKED_CLICK_TARGETS = setOf(
        "pay", "pay now", "confirm payment", "make payment", "place order",
        "buy now", "checkout", "send money", "transfer", "transfer money",
        "withdraw", "invest", "subscribe", "add beneficiary", "scan qr",
        "scan any qr", "net banking", "upi pin", "complete payment",
        "proceed to pay", "continue to payment", "pay with upi", "authorize payment",
        "add to cart", "add item", "add to bag", "proceed to checkout",
        "order now", "place your order", "confirm order", "complete order"
    )

    private val BLOCKED_CLICK_PREFIXES = listOf(
        "pay ₹", "pay $", "pay rs", "pay inr", "transfer ₹", "send ₹",
        "send money to", "pay using", "pay with"
    )

    // Destructive things: allowed only after an explicit yes.
    private val CONFIRM_CLICK_TARGETS = setOf(
        "delete", "delete chat", "delete conversation", "remove", "uninstall",
        "clear data", "clear storage", "reset", "factory reset", "logout",
        "log out", "sign out", "disable", "block", "report", "format", "erase",
        "deactivate", "turn off", "install", "update now", "allow", "grant",
        "enable", "pair", "confirm", "authorize", "authorise", "approve",
        "overwrite", "replace"
    )

    // ---------------------------------------------------------------- packages

    fun isSensitivePackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        if (p in SENSITIVE_PACKAGES) return true
        if (ProtectedApps.isProtected(p)) return true
        return SENSITIVE_PACKAGE_PARTS.any { p.contains(it) }
    }

    fun isSensitiveAppName(name: String): Boolean {
        val n = name.lowercase().trim()
        if (n.isEmpty()) return false
        if (n in SENSITIVE_APP_NAMES) return true
        return SENSITIVE_APP_NAMES.any { n.contains(it) }
    }

    // ---------------------------------------------------------------- screens

    /**
     * True when the screen is asking for a secret: a password field (or a PIN
     * keypad) plus text that mentions a PIN/password/OTP.
     *
     * Requiring both signals keeps this from blocking a normal chat that has an
     * emoji keyboard with digit keys, while still catching custom PIN screens
     * made of individual digit buttons.
     */
    fun secretEntryScreen(
        texts: List<String>,
        hasPasswordField: Boolean,
        digitButtons: Int
    ): Boolean {
        val haystack = texts.joinToString(" ").lowercase()
        if (haystack.isBlank()) return hasPasswordField && digitButtons >= 8
        val mentionsSecret = SECRET_ENTRY_PHRASES.any { haystack.contains(it) }
        if (!mentionsSecret) return hasPasswordField && haystack.contains("password")
        return hasPasswordField || digitButtons >= 8
    }

    /** True when July may safely inspect/capture the current screen. */
    fun canCaptureScreen(
        packageName: String?,
        screenTexts: List<String>,
        hasPasswordField: Boolean = false,
        digitButtons: Int = 0
    ): Boolean = !screenIsSensitive(packageName, screenTexts, hasPasswordField, digitButtons)

    /** True when the visible screen clearly shows payment or credential fields. */
    fun screenIsSensitive(
        packageName: String?,
        texts: List<String>,
        hasPasswordField: Boolean = false,
        digitButtons: Int = 0
    ): Boolean {
        if (isSensitivePackage(packageName)) return true
        val haystack = texts.joinToString(" ").lowercase()
        if (haystack.isBlank()) {
            return hasPasswordField && digitButtons >= 8
        }
        if (haystack.contains("enter upi pin") || haystack.contains("enter otp") ||
            haystack.contains("enter your pin") || haystack.contains("enter pin") ||
            haystack.contains("cvv") || haystack.contains("card number") ||
            haystack.contains("passcode") || haystack.contains("verification code") ||
            haystack.contains("security code") || haystack.contains("m-pin") ||
            haystack.contains("mpin") || haystack.contains("confirm password") ||
            haystack.contains("transaction password") || haystack.contains("atm pin")
        ) return true
        if (secretEntryScreen(texts, hasPasswordField, digitButtons)) return true
        // Ordinary chat text can mention money; do not treat a conversation as
        // a payment screen. Every hard credential phrase above still blocks.
        if (isChatApp(packageName)) return false
        return STRONG_SCREEN_PHRASES.count { haystack.contains(it) } >= 2
    }

    // ---------------------------------------------------------------- clicks

    /**
     * Hard safety guard independent of allowRisky: Play Store never taps
     * Install/Update/Buy, and food apps never tap cart/checkout/pay/order.
     */
    fun isHardBlockedClick(packageName: String?, target: String): Boolean {
        val pkg = packageName?.lowercase()?.trim().orEmpty()
        if (pkg == PlayStoreAssistant.PACKAGE && PlayStoreAssistant.isForbiddenLabel(target)) {
            return true
        }
        if (FoodOrderingAssistant.isFoodPackage(pkg) &&
            FoodOrderingAssistant.isForbiddenLabel(target)
        ) {
            return true
        }
        return false
    }

    /** True when [target] is never allowed on [packageName]. */
    fun isBlockedClickTarget(target: String, packageName: String? = null): Boolean {
        if (packageName != null && isHardBlockedClick(packageName, target)) return true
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

    fun classifyClick(
        packageName: String?,
        target: String,
        screenTexts: List<String>,
        hasPasswordField: Boolean = false,
        digitButtons: Int = 0
    ): Decision {
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "This looks like a payment or banking app, so I won't tap anything here.")
        }
        if (secretEntryScreen(screenTexts, hasPasswordField, digitButtons)) {
            return Decision(Risk.BLOCK, "This screen is asking for a PIN or password, so I won't touch it.")
        }
        if (screenIsSensitive(packageName, screenTexts, hasPasswordField, digitButtons)) {
            return Decision(Risk.BLOCK, "This screen looks like a payment or password screen.")
        }
        val t = target.lowercase().trim()
        if (isHardBlockedClick(packageName, t)) {
            return Decision(
                Risk.BLOCK,
                if (packageName?.lowercase() == PlayStoreAssistant.PACKAGE) {
                    "On the Play Store I only search, so I won't tap Install, Update or Buy."
                } else {
                    "On food apps I only search, so I won't use the cart, checkout or place an order."
                }
            )
        }
        if (isBlockedClickTarget(t)) {
            return Decision(Risk.BLOCK, "That button can move money or complete a payment.")
        }
        if (t in CONFIRM_CLICK_TARGETS) {
            return Decision(Risk.CONFIRM, "That looks destructive, so I need your confirmation.")
        }
        return Decision(Risk.AUTO, "")
    }

    // ---------------------------------------------------------------- settings credentials

    private val SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.google.android.settings",
        "com.samsung.android.settings",
        "com.miui.securitycenter",
        "com.android.settings.intelligence"
    )

    private fun isSettingsPackage(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return false
        return p in SETTINGS_PACKAGES || p.contains(".settings")
    }

    /**
     * July may type a WPA2 hotspot password only after the user explicitly
     * confirmed it. Wi-Fi passwords are never auto-typed; banking/UPI/card
     * fields are always blocked, even inside Settings.
     */
    fun classifySettingsCredentialTyping(
        packageName: String?,
        screenTexts: List<String>,
        isHotspot: Boolean
    ): Decision {
        if (!isSettingsPackage(packageName)) {
            return Decision(Risk.BLOCK, "I only edit credentials inside Android Settings.")
        }
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "This looks like a payment or banking app.")
        }
        val hay = screenTexts.joinToString(" ").lowercase()
        if (listOf(
                "upi pin", "enter otp", "card number", "cvv", "bank", "net banking",
                "payment", "transaction password", "aadhaar", "pan number"
            ).any { hay.contains(it) }
        ) {
            return Decision(Risk.BLOCK, "This screen is asking for financial credentials.")
        }
        if (isHotspot && listOf(
                "hotspot", "tether", "portable hotspot", "wi-fi hotspot", "wifi hotspot"
            ).any { hay.contains(it) }
        ) {
            return Decision(Risk.AUTO, "")
        }
        // A Wi-Fi network password must be entered by the user on screen.
        return Decision(Risk.CONFIRM, "Please enter the Wi-Fi password on screen, sir.")
    }

    /** True only for a Settings package with a clear hotspot context. */
    fun isHotspotSettingsScreen(packageName: String?, screenTexts: List<String>): Boolean {
        if (!isSettingsPackage(packageName)) return false
        val hay = screenTexts.joinToString(" ").lowercase()
        return listOf(
            "hotspot", "tether", "portable hotspot", "wi-fi hotspot", "wifi hotspot"
        ).any { hay.contains(it) }
    }

    // ---------------------------------------------------------------- typing

    fun classifyType(
        packageName: String?,
        focusedFieldIsPassword: Boolean,
        screenTexts: List<String>,
        digitButtons: Int = 0,
        hasPasswordField: Boolean = false
    ): Decision {
        if (focusedFieldIsPassword) {
            return Decision(Risk.BLOCK, "I never type into password, PIN or OTP fields.")
        }
        if (isSensitivePackage(packageName)) {
            return Decision(Risk.BLOCK, "I don't type inside payment or banking apps.")
        }
        if (secretEntryScreen(screenTexts, hasPasswordField, digitButtons)) {
            return Decision(Risk.BLOCK, "This screen is asking for a PIN or password, so I won't type here.")
        }
        if (screenIsSensitive(packageName, screenTexts)) {
            return Decision(Risk.BLOCK, "This screen looks like it is asking for payment or login details.")
        }
        return Decision(Risk.AUTO, "")
    }

    /**
     * Read-only tools must never be delayed by the low-confidence confirmation
     * downgrade. They either answer or fail; they cannot change the phone.
     */
    private val READ_ONLY_TOOLS = setOf(
        "get_device_status", "read_notifications", "read_screen",
        "look_at_screen_or_camera", "gmail_unread_summary", "gmail_sender_summary",
        "go_home", "press_back", "scroll_down"
    )

    fun isReadOnlyTool(name: String): Boolean = name in READ_ONLY_TOOLS
}

/**
 * Strict privacy filter for Gmail summaries. Banking, UPI, OTP, verification
 * and password-reset mail is never read aloud and never leaves the phone, even
 * to the cloud model that writes replies.
 *
 * Kept pure so the exclusion list can be tested without Android.
 */
object GmailPrivacy {

    /** Always sensitive, even as a substring ("OTP", "2FA"). */
    private val ALWAYS = listOf(
        "otp", "one-time password", "one time password", "verification code",
        "verify your", "verification", "two-factor", "two factor", "2fa",
        "password reset", "reset your password", "security alert",
        "security code", "sign-in attempt", "login attempt", "suspicious sign",
        "unusual activity", "account recovery", "authentication code"
    )

    /** Sensitive only as whole words, so "banking" mail is caught but not "embankment". */
    private val WORDS = listOf(
        "bank", "banking", "upi", "ifsc", "neft", "imps", "cheque",
        "transaction", "transactions", "debited", "credited", "refund",
        "wallet", "loan", "emi", "statement", "invoice", "payment",
        "billing", "credit", "debit", "card", "netbanking"
    )

    fun isSensitive(sender: String?, subject: String?, snippet: String? = null): Boolean {
        val hay = listOf(sender, subject, snippet)
            .joinToString(" ")
            .lowercase(java.util.Locale.US)
            .replace(Regex("\\s+"), " ")
        if (hay.isBlank()) return false
        if (ALWAYS.any { hay.contains(it) }) return true
        return WORDS.any { word ->
            Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(hay)
        }
    }
}

