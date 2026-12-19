package com.july.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure parsing and safety helpers for Batch 3: social apps, browser tabs,
 * Play Store search-only, food-app search-only and destructive request guards.
 *
 * Kept free of Android types so every refusal and route is unit-testable.
 */

object SocialAppAssistant {

    const val INSTAGRAM = "com.instagram.android"
    const val FACEBOOK = "com.facebook.katana"
    const val MESSENGER = "com.facebook.orca"

    private val SOCIAL_PACKAGES = setOf(INSTAGRAM, FACEBOOK, MESSENGER)

    enum class Action { OPEN, SEARCH, OPEN_MESSAGES }

    data class Request(
        val appName: String,
        val action: Action,
        val query: String = ""
    )

    fun isSocialPackage(pkg: String?): Boolean = pkg in SOCIAL_PACKAGES

    /** Canonical spoken app name, or null when the text names no social app. */
    fun canonicalApp(text: String?): String? {
        val t = text?.lowercase(Locale.US) ?: return null
        return when {
            Regex("\\b(?:instagram|insta)\\b").containsMatchIn(t) -> "Instagram"
            Regex("\\bmessenger\\b").containsMatchIn(t) -> "Messenger"
            Regex("\\bfacebook\\b").containsMatchIn(t) -> "Facebook"
            else -> null
        }
    }

    private val SEARCH_VERB = Regex(
        "\\b(?:search|find|look\\s+for|look\\s+up)\\b", RegexOption.IGNORE_CASE
    )
    private val MESSAGES_WORD = Regex(
        "\\b(?:messages?|chats?|dms?|direct\\s+messages?|inbox)\\b",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(?:app\\s+)?" +
            "(instagram|insta|facebook|messenger)\\s+(?:and\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+" +
            "(?:for\\s+)?(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_IN = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s+" +
            "(?:in|on|inside|with|using)\\s+(?:the\\s+)?(?:app\\s+)?" +
            "(instagram|insta|facebook|messenger)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_APP_FOR = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+" +
            "(instagram|insta|facebook|messenger)\\s+(?:for\\s+)?(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val MESSAGES_OPEN = Regex(
        "^(?:please\\s+)?(?:open|show|check|go\\s+to|read|view)\\s+(?:my\\s+|the\\s+)?" +
            "(?:instagram|insta|facebook|messenger)?\\s*(?:app\\s+)?(?:messages?|chats?|dms?|direct\\s+messages?|inbox)" +
            "(?:\\s+(?:on|in|from)\\s+(?:the\\s+)?(instagram|insta|facebook|messenger))?" +
            "(?:\\s+(?:from|with|for)\\s+(.+?))?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val MESSAGES_APP_FIRST = Regex(
        "^(?:please\\s+)?(?:open|show|check|go\\s+to|read|view)\\s+(?:the\\s+)?" +
            "(instagram|insta|facebook|messenger)\\s+(?:app\\s+)?(?:messages?|chats?|dms?|direct\\s+messages?|inbox)" +
            "(?:\\s+(?:from|with|for)\\s+(.+?))?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_APP = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+|my\\s+)?" +
            "(?:app\\s+)?(instagram|insta|facebook|messenger)(?:\\s+app)?\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun canonical(raw: String?): String? = when (
        raw?.trim()?.lowercase(Locale.US)
    ) {
        "instagram", "insta" -> "Instagram"
        "facebook" -> "Facebook"
        "messenger" -> "Messenger"
        else -> null
    }

    private fun cleanQuery(raw: String): String = raw
        .trim()
        .trim(' ', '"', '\'', ',', '.', '!', '?')
        .replace(
            Regex("\\s+(?:on|in|inside)\\s+(?:instagram|insta|facebook|messenger)\\s*$",
                RegexOption.IGNORE_CASE),
            ""
        )
        .trim(' ', '"', '\'', ',', '.', '!', '?')

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        SEARCH_OPEN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[2])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[1]) ?: return null, Action.SEARCH, query)
            }
        }
        SEARCH_IN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[2]) ?: return null, Action.SEARCH, query)
            }
        }
        SEARCH_APP_FOR.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[2])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[1]) ?: return null, Action.SEARCH, query)
            }
        }
        OPEN_APP.find(text)?.let { m ->
            return Request(canonical(m.groupValues[1]) ?: return null, Action.OPEN)
        }
        MESSAGES_APP_FIRST.find(text)?.let { m ->
            return Request(
                canonical(m.groupValues[1]) ?: return null,
                Action.OPEN_MESSAGES,
                cleanQuery(m.groupValues.getOrElse(2) { "" })
            )
        }
        MESSAGES_OPEN.find(text)?.let { m ->
            val named = m.groupValues.getOrElse(1) { "" }
            val app = canonical(named)
                ?: if (Regex("\\bmessenger\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
                    "Messenger"
                } else if (Regex("\\bfacebook\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
                    "Facebook"
                } else if (Regex("\\b(?:instagram|insta)\\b", RegexOption.IGNORE_CASE)
                        .containsMatchIn(text)
                ) {
                    "Instagram"
                } else {
                    null
                }
            if (app != null) {
                return Request(
                    app,
                    Action.OPEN_MESSAGES,
                    cleanQuery(m.groupValues.getOrElse(2) { "" })
                )
            }
        }
        return null
    }
}

object BrowserAssistant {

    const val CHROME = "com.android.chrome"
    const val GOOGLE = "com.google.android.googlequicksearchbox"

    enum class Action { OPEN, SEARCH, NEW_TAB, CLOSE_TAB, SWITCH_TAB, NEXT_TAB, PREVIOUS_TAB }

    data class Request(
        val appName: String,
        val action: Action,
        val query: String = "",
        val target: String = "",
        val index: Int = 0
    )

    fun isBrowserAppPackage(pkg: String?): Boolean = pkg == CHROME || pkg == GOOGLE

    fun canonicalApp(text: String?): String? {
        val t = text?.lowercase(Locale.US) ?: return null
        return when {
            Regex("\\bchrome\\b").containsMatchIn(t) -> "Chrome"
            Regex("\\bgoogle\\b").containsMatchIn(t) &&
                !Regex("\\bgoogle\\s+(?:maps|drive|photos|play|meet|docs|sheets|slides)\\b")
                    .containsMatchIn(t) -> "Google"
            else -> null
        }
    }

    private val NEW_TAB = Regex(
        "\\b(?:open|create|make|start|add)\\s+(?:a\\s+|an\\s+|the\\s+|me\\s+)?new\\s+tab\\b|" +
            "\\bnew\\s+tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val CLOSE_TAB = Regex(
        "\\b(?:close|shut)\\s+(?:(?:this|the|current|that|active|a)\\s+){0,2}tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val NEXT_TAB = Regex(
        "\\b(?:next|switch\\s+to\\s+(?:the\\s+)?next|go\\s+to\\s+(?:the\\s+)?next)\\s+tab\\b|" +
            "\\bswitch\\s+tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val PREVIOUS_TAB = Regex(
        "\\b(?:previous|prev|last)\\s+tab\\b|" +
            "\\bgo\\s+to\\s+(?:the\\s+)?(?:previous|prev|last)\\s+tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val SWITCH_NUMBER = Regex(
        "\\b(?:switch|go)\\s+to\\s+(?:the\\s+)?tab\\s*(\\d+)\\b|" +
            "\\b(?:switch|go)\\s+to\\s+(?:the\\s+)?(?:first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th)\\s+tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val SWITCH_NAMED = Regex(
        "\\b(?:switch|go)\\s+to\\s+(?:the\\s+)?(.+?)\\s+tab\\b",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(chrome|google|google\\s+app|browser)\\s+" +
            "(?:and\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_IN = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s+" +
            "(?:in|on|using|with)\\s+(?:the\\s+)?(chrome|google|google\\s+app|browser)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val GOOGLE_QUERY = Regex(
        "^(?:please\\s+)?google\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE
    )
    private val OPEN_APP = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?" +
            "(chrome|google|google\\s+app|browser)(?:\\s+app)?\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun canonical(raw: String?): String? {
        val t = raw?.trim()?.lowercase(Locale.US) ?: return null
        return if (t.contains("chrome") || t.contains("browser")) "Chrome" else "Google"
    }

    private fun cleanQuery(raw: String): String = raw
        .trim()
        .trim(' ', '"', '\'', ',', '.', '!', '?')
        .replace(
            Regex("\\s+(?:on|in|using|with)\\s+(?:chrome|google|google\\s+app|browser)\\s*$",
                RegexOption.IGNORE_CASE),
            ""
        )
        .trim(' ', '"', '\'', ',', '.', '!', '?')

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val app = canonicalApp(text)
        val op = if (text.contains("chrome", ignoreCase = true)) "Chrome" else "Google"
        // Search is checked before tab phrases so "search new tab in Chrome"
        // stays a query rather than a tab command.
        SEARCH_OPEN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[2])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[1]) ?: "Google", Action.SEARCH, query)
            }
        }
        SEARCH_IN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[2]) ?: "Google", Action.SEARCH, query)
            }
        }
        GOOGLE_QUERY.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty() && !query.startsWith("maps", true) &&
                !query.startsWith("drive", true) && !query.startsWith("play", true)
            ) {
                return Request("Google", Action.SEARCH, query)
            }
        }
        // Tab actions may omit the app name; they apply to the active browser
        // or the explicitly named one.
        if (NEW_TAB.containsMatchIn(text) && !text.contains("reopen", true)) {
            return Request(app ?: op, Action.NEW_TAB)
        }
        if (CLOSE_TAB.containsMatchIn(text)) {
            return Request(app ?: op, Action.CLOSE_TAB)
        }
        if (PREVIOUS_TAB.containsMatchIn(text)) {
            return Request(app ?: op, Action.PREVIOUS_TAB)
        }
        if (NEXT_TAB.containsMatchIn(text)) {
            return Request(app ?: op, Action.NEXT_TAB)
        }
        SWITCH_NUMBER.find(text)?.let { m ->
            val num = m.groupValues[1].toIntOrNull()
            val index = num ?: when {
                Regex("\\b(?:first|1st)\\b").containsMatchIn(m.value) -> 1
                Regex("\\b(?:second|2nd)\\b").containsMatchIn(m.value) -> 2
                Regex("\\b(?:third|3rd)\\b").containsMatchIn(m.value) -> 3
                Regex("\\b(?:fourth|4th)\\b").containsMatchIn(m.value) -> 4
                else -> 5
            }
            return Request(app ?: op, Action.SWITCH_TAB, index = index)
        }
        SWITCH_NAMED.find(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && target.lowercase(Locale.US) !in setOf("next", "previous", "prev")) {
                return Request(app ?: op, Action.SWITCH_TAB, target = target)
            }
        }
        OPEN_APP.find(text)?.let { m ->
            return Request(canonical(m.groupValues[1]) ?: "Chrome", Action.OPEN)
        }
        return null
    }

    /** Chrome/Google destructive actions July must refuse outright. */
    fun isDestructiveRequest(raw: String?): Boolean {
        val t = raw?.lowercase(Locale.US) ?: return false
        val explicitBrowser = Regex("\\b(?:chrome|browser|google|incognito|website\\s+data|site\\s+data|browsing)\\b")
            .containsMatchIn(t)
        val clearVerb = Regex("\\b(?:clear|delete|erase|wipe|remove|reset)\\b").containsMatchIn(t)
        if (!clearVerb) return false
        val dataWord = Regex("\\b(?:history|cache|cached\\s+images|cookies|browsing\\s+data|site\\s+data|website\\s+data|downloads?|saved\\s+passwords?|autofill)\\b")
            .containsMatchIn(t)
        if (!dataWord) return false
        return explicitBrowser || Regex("\\b(?:history|cache|browsing\\s+data|cookies)\\b")
            .containsMatchIn(t)
    }

    fun destructiveRefusal(): String =
        "I won't clear browsing history, cache, cookies, or site data, sir."
}

object PlayStoreAssistant {

    const val PACKAGE = "com.android.vending"

    data class Request(val appName: String, val query: String? = null)

    fun isPlayStorePackage(pkg: String?): Boolean = pkg == PACKAGE

    fun mentions(raw: String?): Boolean {
        val t = raw?.lowercase(Locale.US) ?: return false
        return Regex("\\b(?:google\\s+)?play\\s*store\\b|\\bplay\\s+store\\b").containsMatchIn(t)
    }

    private val SEARCH_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(?:google\\s+)?play\\s*store\\s+" +
            "(?:and\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_IN = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s+" +
            "(?:in|on|inside)\\s+(?:the\\s+)?(?:google\\s+)?play\\s*store\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_STORE_FOR = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:the\\s+)?(?:google\\s+)?play\\s*store\\s+" +
            "for\\s+(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_STORE = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(?:google\\s+)?play\\s*store" +
            "(?:\\s+app)?\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun cleanQuery(raw: String): String = raw
        .trim()
        .trim(' ', '"', '\'', ',', '.', '!', '?')
        .replace(
            Regex("\\s+(?:on|in|inside)\\s+(?:the\\s+)?(?:google\\s+)?play\\s*store\\s*$",
                RegexOption.IGNORE_CASE),
            ""
        )
        .trim(' ', '"', '\'', ',', '.', '!', '?')

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        SEARCH_OPEN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) return Request("Play Store", query)
        }
        SEARCH_IN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) return Request("Play Store", query)
        }
        SEARCH_STORE_FOR.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) return Request("Play Store", query)
        }
        OPEN_STORE.find(text)?.let { return Request("Play Store") }
        return null
    }

    private val FORBIDDEN_ACTION = Regex(
        "\\b(?:install|reinstall|uninstall|update|upgrade|buy|purchase|subscribe|rate\\s+and\\s+review)\\b",
        RegexOption.IGNORE_CASE
    )

    /** True for spoken install/update/buy requests on the Play Store. */
    fun isForbiddenRequest(raw: String?): Boolean {
        val t = raw?.trim()?.lowercase(Locale.US) ?: return false
        if (t.isEmpty()) return false
        if (!FORBIDDEN_ACTION.containsMatchIn(t)) return false
        if (mentions(t)) return true
        // "install WhatsApp" / "update Chrome" clearly targets the store even
        // when the user does not say "Play Store".
        return Regex("^(?:please\\s+)?(?:install|reinstall|uninstall)\\b").containsMatchIn(t) ||
            Regex("^(?:please\\s+)?(?:update|upgrade|buy|purchase)\\s+" +
                "(?:the\\s+)?(?:app\\s+)?[a-z0-9][a-z0-9 .'-]*$").containsMatchIn(t) &&
            Regex("\\b(?:app|chrome|whatsapp|instagram|facebook|youtube|play\\s*store)\\b")
                .containsMatchIn(t)
    }

    fun refusalSpeech(): String =
        "I only search on the Play Store, sir. I won't install, update, or buy apps for you."

    /** Labels that are hard-blocked on every Play Store screen. */
    private val FORBIDDEN_LABELS = listOf(
        "install", "install now", "update", "update now", "buy", "buy now",
        "purchase", "purchase now", "subscribe", "uninstall", "open with purchase",
        "in-app purchase", "add to cart"
    )

    fun isForbiddenLabel(raw: String?): Boolean {
        val t = raw?.lowercase(Locale.US)?.replace(Regex("\\s+"), " ")?.trim() ?: return false
        if (t.isEmpty()) return false
        if (t in FORBIDDEN_LABELS) return true
        return t.startsWith("install") || t.startsWith("update") ||
            t.startsWith("buy ") || t.startsWith("purchase") ||
            Regex("\\binstall\\b").containsMatchIn(t) ||
            Regex("\\bupdate\\b").containsMatchIn(t)
    }
}

object FoodOrderingAssistant {

    const val SWIGGY = "in.swiggy.android"
    const val ZOMATO = "com.application.zomato"

    private val FOOD_PACKAGES = setOf(SWIGGY, ZOMATO)

    data class Request(val appName: String, val query: String? = null)

    fun isFoodPackage(pkg: String?): Boolean = pkg in FOOD_PACKAGES

    fun canonicalApp(text: String?): String? {
        val t = text?.lowercase(Locale.US) ?: return null
        return when {
            Regex("\\bswiggy\\b").containsMatchIn(t) -> "Swiggy"
            Regex("\\bzomato\\b").containsMatchIn(t) -> "Zomato"
            else -> null
        }
    }

    private val SEARCH_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(swiggy|zomato)\\s+" +
            "(?:and\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_IN = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:for\\s+)?(.+?)\\s+" +
            "(?:in|on|inside)\\s+(?:the\\s+)?(swiggy|zomato)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_APP_FOR = Regex(
        "^(?:please\\s+)?(?:search|find|look\\s+for|look\\s+up)\\s+(?:the\\s+)?(swiggy|zomato)\\s+" +
            "for\\s+(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_APP = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?(swiggy|zomato)" +
            "(?:\\s+app)?\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun canonical(raw: String?): String? = when (
        raw?.trim()?.lowercase(Locale.US)
    ) {
        "swiggy" -> "Swiggy"
        "zomato" -> "Zomato"
        else -> null
    }

    private fun cleanQuery(raw: String): String = raw
        .trim()
        .trim(' ', '"', '\'', ',', '.', '!', '?')
        .replace(
            Regex("\\s+(?:on|in|inside)\\s+(?:the\\s+)?(?:swiggy|zomato)\\s*$",
                RegexOption.IGNORE_CASE),
            ""
        )
        .trim(' ', '"', '\'', ',', '.', '!', '?')

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        SEARCH_OPEN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[2])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[1]) ?: return null, query)
            }
        }
        SEARCH_IN.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[1])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[2]) ?: return null, query)
            }
        }
        SEARCH_APP_FOR.find(text)?.let { m ->
            val query = cleanQuery(m.groupValues[2])
            if (query.isNotEmpty()) {
                return Request(canonical(m.groupValues[1]) ?: return null, query)
            }
        }
        OPEN_APP.find(text)?.let { m ->
            return Request(canonical(m.groupValues[1]) ?: return null)
        }
        return null
    }

    private val FORBIDDEN_ACTION = Regex(
        "\\b(?:add\\b[^.!?]{0,40}\\bto\\s+(?:the\\s+)?cart|add\\s+(?:an?\\s+)?item|" +
            "add\\s+to\\s+cart|check\\s*out|checkout|place\\s+(?:the\\s+|my\\s+)?order|" +
            "confirm\\s+(?:the\\s+|my\\s+)?order|order\\s+now|proceed\\s+to\\s+(?:pay|checkout)|" +
            "make\\s+(?:the\\s+)?payment|pay|buy\\s+now|complete\\s+(?:the\\s+)?order|" +
            "submit\\s+(?:the\\s+)?order)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isForbiddenRequest(raw: String?): Boolean {
        val t = raw?.trim()?.lowercase(Locale.US) ?: return false
        if (t.isEmpty()) return false
        if (!FORBIDDEN_ACTION.containsMatchIn(t)) return false
        // Scope to food apps or unmistakable cart/order commands.
        return canonicalApp(t) != null ||
            Regex("\\b(?:cart|checkout|check\\s*out|place\\s+order|order\\s+now|food\\s+order)\\b")
                .containsMatchIn(t)
    }

    fun refusalSpeech(): String =
        "I can only search on Swiggy and Zomato, sir. I won't add items to the cart, " +
            "check out, pay, or place an order."

    private val FORBIDDEN_LABELS = setOf(
        "add", "add item", "add to cart", "add to bag", "add more",
        "checkout", "check out", "proceed to checkout", "proceed to cart",
        "place order", "place your order", "confirm order", "order now",
        "submit order", "pay", "pay now", "proceed to pay", "make payment",
        "complete order", "buy now", "view cart and checkout"
    )

    fun isForbiddenLabel(raw: String?): Boolean {
        val t = raw?.lowercase(Locale.US)?.replace(Regex("\\s+"), " ")?.trim() ?: return false
        if (t.isEmpty()) return false
        if (t in FORBIDDEN_LABELS) return true
        return Regex("^add\\b.*\\bcart\\b").containsMatchIn(t) ||
            Regex("^add\\s+(?:item|to\\s+cart)").containsMatchIn(t) ||
            Regex("^proceed\\s+to\\s+(?:checkout|pay|cart)").containsMatchIn(t) ||
            Regex("^place\\s+(?:your\\s+|the\\s+)?order").containsMatchIn(t) ||
            Regex("^pay\\s+(?:now|₹|rs|inr|\\d)").containsMatchIn(t)
    }
}

data class BlockedRequest(val kind: String, val speech: String)

/** Early spoken refusals for hard-blocked Batch 3 actions. */
object BlockedRequests {

    fun check(raw: String?): BlockedRequest? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (BrowserAssistant.isDestructiveRequest(text)) {
            return BlockedRequest("browser_destructive", BrowserAssistant.destructiveRefusal())
        }
        if (PlayStoreAssistant.isForbiddenRequest(text)) {
            return BlockedRequest("play_store_forbidden", PlayStoreAssistant.refusalSpeech())
        }
        if (FoodOrderingAssistant.isForbiddenRequest(text)) {
            return BlockedRequest("food_forbidden", FoodOrderingAssistant.refusalSpeech())
        }
        return null
    }
}

/**
 * Deterministic local router for Batch 3 spoken commands. Runs only after
 * LocalCommands.parse declines, so existing local parsing tests stay intact.
 */
object Batch3CommandRouter {

    private fun response(name: String, args: JSONObject): JSONObject =
        JSONObject()
            .put("type", "call")
            .put("success", true)
            .put(
                "function_calls",
                JSONArray().put(
                    JSONObject().put("name", name).put("arguments", args)
                )
            )
            .put("confidence", 0.99)

    // Shared Maps phrasing: "navigate to X", "navigate me to X", "make a
    // route to X", "find/give/show the way to/for X", "directions to X".
    private const val NAVIGATE_PREFIX =
        "(?:(?:navigate|drive|take|route)\\s+(?:me\\s+)?(?:to\\s+)?|" +
            "(?:make|get|show|give\\s+me|start|find)\\s+(?:me\\s+)?(?:a\\s+|the\\s+)?" +
            "(?:route|directions?|way)\\s+(?:to|for)\\s+|" +
            "(?:directions|route|go)\\s+(?:to\\s+)?)"

    private val NAVIGATE_FROM = Regex(
        "^(?:please\\s+)?$NAVIGATE_PREFIX" +
            "(.+?)\\s+from\\s+(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val NAVIGATE = Regex(
        "^(?:please\\s+)?$NAVIGATE_PREFIX(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun cleanPlace(raw: String): String = raw
        .trim()
        .trim(' ', '"', '\'', ',', '.', '!', '?')
        .replace(Regex("\\s+"), " ")

    fun route(raw: String?): JSONObject? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (BlockedRequests.check(text) != null) return null

        PlayStoreAssistant.parse(text)?.let { req ->
            return if (req.query == null) {
                response("open_app", JSONObject().put("app_name", req.appName))
            } else {
                response(
                    "search_in_app",
                    JSONObject().put("app_name", req.appName).put("query", req.query)
                )
            }
        }

        FoodOrderingAssistant.parse(text)?.let { req ->
            return if (req.query == null) {
                response("open_app", JSONObject().put("app_name", req.appName))
            } else {
                response(
                    "search_in_app",
                    JSONObject().put("app_name", req.appName).put("query", req.query)
                )
            }
        }

        SocialAppAssistant.parse(text)?.let { req ->
            return when (req.action) {
                SocialAppAssistant.Action.SEARCH -> response(
                    "search_in_app",
                    JSONObject().put("app_name", req.appName).put("query", req.query)
                )
                SocialAppAssistant.Action.OPEN_MESSAGES -> {
                    val args = JSONObject().put("app_name", req.appName)
                    if (req.query.isNotBlank()) args.put("query", req.query)
                    response("open_social_messages", args)
                }
                SocialAppAssistant.Action.OPEN ->
                    response("open_app", JSONObject().put("app_name", req.appName))
            }
        }

        BrowserAssistant.parse(text)?.let { req ->
            return when (req.action) {
                BrowserAssistant.Action.SEARCH -> response(
                    "web_search",
                    JSONObject().put("query", req.query).put("app", req.appName)
                )
                BrowserAssistant.Action.OPEN ->
                    response("open_app", JSONObject().put("app_name", req.appName))
                else -> {
                    val action = when (req.action) {
                        BrowserAssistant.Action.NEW_TAB -> "new"
                        BrowserAssistant.Action.CLOSE_TAB -> "close"
                        BrowserAssistant.Action.SWITCH_TAB -> "switch"
                        BrowserAssistant.Action.NEXT_TAB -> "next"
                        BrowserAssistant.Action.PREVIOUS_TAB -> "previous"
                        else -> "new"
                    }
                    val args = JSONObject()
                        .put("action", action)
                        .put("app_name", req.appName)
                    if (req.target.isNotBlank()) args.put("target", req.target)
                    if (req.index > 0) args.put("index", req.index)
                    response("browser_tab", args)
                }
            }
        }

        NAVIGATE_FROM.find(text)?.let { m ->
            val destination = cleanPlace(m.groupValues[1])
            val origin = MapsAssistant.cleanStartPoint(cleanPlace(m.groupValues[2]))
            if (destination.isNotEmpty()) {
                val args = JSONObject().put("destination", destination)
                if (origin.isNotEmpty()) args.put("origin", origin)
                return response("navigate_to", args)
            }
        }
        NAVIGATE.find(text)?.let { m ->
            val destination = cleanPlace(m.groupValues[1])
            if (destination.isNotEmpty() && destination.lowercase(Locale.US) != "home") {
                return response(
                    "navigate_to",
                    JSONObject().put("destination", destination)
                )
            }
        }
        return null
    }
}
