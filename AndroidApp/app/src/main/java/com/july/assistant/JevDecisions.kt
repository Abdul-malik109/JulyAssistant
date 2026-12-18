package com.july.assistant

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks a multi-step automation so a manual screen touch can stop it.
 *
 * The accessibility service calls [onUserTouch] for
 * [android.view.accessibility.AccessibilityEvent.TYPE_TOUCH_INTERACTION_START];
 * every loop iteration calls [shouldContinue] before doing more work. The state
 * is intentionally a tiny process-local singleton so it is trivially testable
 * without Android.
 */
object AutomationGuard {

    private val automating = AtomicBoolean(false)
    private val aborted = AtomicBoolean(false)
    /** Nested begin/end pairs (a tool runs inside a multi-step plan). */
    private val depth = AtomicInteger(0)

    val isAutomating: Boolean get() = automating.get()
    val automationAbortedByUser: Boolean get() = aborted.get()

    fun begin() {
        depth.incrementAndGet()
        aborted.set(false)
        automating.set(true)
    }

    fun end() {
        if (depth.decrementAndGet() > 0) return
        depth.set(0)
        automating.set(false)
        aborted.set(false)
    }

    /** True only while an automation is running and the user has touched the screen. */
    fun onUserTouch() {
        if (automating.get()) aborted.set(true)
    }

    /** Loop guard: false once the user has taken over the screen. */
    fun shouldContinue(): Boolean = !(automating.get() && aborted.get())
}

/**
 * Thin decision objects built on [JevClient]. They keep the four high-value
 * workflows readable in [AssistantService] and fall back safely when no Jev
 * key is configured or the network is unavailable.
 */
object JevSafetyGate {

    const val UNSAFE_THRESHOLD = 0.75

    private const val QUESTION =
        "Does this screen show a bank balance, UPI PIN pad, password entry, OTP, " +
            "credit card checkout or any other financial credential form?"

    fun available(): Boolean = JevClient.configured()

    /**
     * Returns true when Jev believes the screen is sensitive. A missing key or
     * a failed call returns false, so ActionPolicy remains the primary gate.
     */
    fun isUnsafe(imageJpeg: ByteArray?): Boolean {
        if (imageJpeg == null || imageJpeg.isEmpty()) return false
        val score = JevClient.score(QUESTION, imageJpeg)
        Log.d("JulyJev", "Safety score=${score ?: -1.0}")
        return score != null && score >= UNSAFE_THRESHOLD
    }
}

object JevBoxLocator {

    /**
     * Captures one frame, asks Jev Box for [target], and taps its centre.
     * Returns false immediately when Jev is unavailable.
     */
    fun locateAndTap(
        svc: JulyAccessibilityService?,
        target: String,
        imageJpeg: ByteArray? = null
    ): Boolean {
        if (!JevClient.configured() || svc == null || target.isBlank()) return false
        val frame = imageJpeg ?: svc.takeScreenshotJpeg()
        val box = JevClient.locate(target, frame) ?: return false
        if (!box.looksUsable()) return false
        return if (box.normalized) {
            svc.tapNormalizedBox(box.top, box.bottom, box.left, box.right)
        } else {
            svc.tapPixelPoint(box.centerX(0), box.centerY(0))
        }
    }

    /**
     * Taps [target] when Jev Box finds it and Jev is configured; otherwise
     * returns false without touching the screen. Used as a visual fallback for
     * icon-only Send/call buttons.
     */
    fun locateIfPresent(
        svc: JulyAccessibilityService?,
        target: String,
        imageJpeg: ByteArray? = null
    ): Boolean = locateAndTap(svc, target, imageJpeg)
}

object JevDisambiguator {

    /**
     * Ranks closely matching candidates with Jev Choice. Returns null when Jev
     * is not configured or cannot choose, so the caller keeps its existing
     * "which one?" confirmation flow.
     */
    fun pick(
        candidates: List<String>,
        query: String,
        context: String = ""
    ): JevClient.ChoiceResult? {
        if (!JevClient.configured() || candidates.size < 2) return null
        val criteria = buildString {
            append("Choose the contact/network/file that best matches the user's phrase \"")
            append(query)
            append("\". Prefer the most recent, most likely, and most exact match.")
            if (context.isNotBlank()) {
                append(" Context: ")
                append(context)
            }
        }
        val result = JevClient.choose(
            input = "The user said \"$query\". Which candidate did they mean?",
            options = candidates,
            criteria = criteria
        ) ?: return null
        return result.takeIf { it.confidence >= 0.55 }
    }
}

/**
 * Fast intent router between [LocalCommands] and Brain.
 *
 * Local grammar always wins. Only when it has no confident answer does July ask
 * Jev Choice to pick one of the top action categories; a category is used only
 * when the answer is decisive ([ROUTE_THRESHOLD]) *and* July can extract the
 * arguments locally. Anything else falls through to Brain unchanged, so the
 * app behaves exactly as before when no Jev key is configured.
 */
object JevIntentRouter {

    const val ROUTE_THRESHOLD = 0.82

    val CATEGORIES = listOf(
        "play_music",
        "control_voice_recorder",
        "drive_search_and_share",
        "switch_google_account",
        "wifi_control",
        "hotspot_control",
        "audio_control",
        "brightness_control",
        "quick_tile_control",
        "clear_recent_apps",
        "delete_alarm",
        "dismiss_timer",
        "general_chat"
    )

    /** Pure threshold predicate, kept separate so it is easy to test. */
    fun accepts(confidence: Double): Boolean = confidence >= ROUTE_THRESHOLD

    /**
     * Returns the chosen action category, or null when Jev is absent, unsure,
     * or picked general chat (which is Brain's job).
     */
    fun route(text: String): String? {
        if (text.isBlank() || !JevClient.configured()) return null
        val result = JevClient.choose(
            input = "The user said: \"$text\"",
            options = CATEGORIES,
            criteria = "Pick the single action category that best fits this request. " +
                "Use general_chat when it is conversation, a question, or anything not " +
                "one of the concrete device actions."
        ) ?: return null
        Log.d("JulyJev", "Intent ${result.label} confidence=${result.confidence}")
        if (!accepts(result.confidence)) return null
        val category = result.label.trim()
        if (category !in CATEGORIES || category == "general_chat") return null
        return category
    }

    /** Routes a category to a concrete tool plus locally extracted arguments. */
    fun focusedCall(category: String, text: String): Pair<String, JSONObject>? {
        val clean = text.trim()
        val lower = clean.lowercase()
        return when (category) {
            "play_music" -> {
                val query = extractAfter(
                    clean,
                    "^(?:please\\s+)?(?:play|listen\\s+to|put\\s+on)\\s+(?:the\\s+)?(?:song\\s+)?",
                    "\\s+(?:on|in|from)\\s+[a-z0-9 .]+$"
                )?.takeIf { it.length in 1..80 } ?: return null
                "play_music" to JSONObject().put("query", query)
            }
            "control_voice_recorder" -> {
                val action = when {
                    Regex("\\b(stop)\\b").containsMatchIn(lower) -> "stop"
                    Regex("\\b(pause|hold)\\b").containsMatchIn(lower) -> "pause"
                    Regex("\\b(resume|continue)\\b").containsMatchIn(lower) -> "resume"
                    Regex("\\b(save)\\b").containsMatchIn(lower) -> "save"
                    Regex("\\b(list|recordings)\\b").containsMatchIn(lower) -> "list"
                    lower.contains("play") -> "play_recent"
                    else -> "start"
                }
                "control_voice_recorder" to JSONObject().put("action", action)
            }
            "drive_search_and_share" -> {
                val query = extractAfter(
                    clean,
                    "^(?:please\\s+)?(?:search|find|look\\s+for|share)\\s+(?:for\\s+)?",
                    "\\s+(?:on|in|from)\\s+(?:google\\s+)?drive$"
                ) ?: return null
                "drive_search_and_share" to JSONObject().put("query", query)
            }
            "switch_google_account" -> {
                val hint = Regex("\\b(?:to|into)\\s+(.+?)(?:\\s+account)?\\s*$", RegexOption.IGNORE_CASE)
                    .find(clean)?.groupValues?.get(1)?.trim() ?: return null
                val args = JSONObject().put("account_hint", hint)
                GoogleAccountTarget.explicitTarget(clean)?.let { args.put("target_app", it) }
                "switch_google_account" to args
            }
            "wifi_control" -> {
                val action = when {
                    Regex("\\b(off|disable)\\b").containsMatchIn(lower) -> "off"
                    Regex("\\b(on|enable)\\b").containsMatchIn(lower) -> "on"
                    Regex("\\bconnect\\b").containsMatchIn(lower) -> "connect"
                    else -> "status"
                }
                val args = JSONObject().put("action", action)
                Regex("\\b(?:to|network)\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE)
                    .find(clean)?.groupValues?.get(1)?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { args.put("network_name", it) }
                "wifi_control" to args
            }
            "hotspot_control" -> {
                val action = when {
                    Regex("\\b(off|disable|stop)\\b").containsMatchIn(lower) -> "off"
                    Regex("\\b(on|enable|start)\\b").containsMatchIn(lower) -> "on"
                    Regex("\\b(password|configure)\\b").containsMatchIn(lower) -> "configure"
                    else -> "status"
                }
                "hotspot_control" to JSONObject().put("action", action)
            }
            "audio_control" -> {
                val mode = when {
                    Regex("\\b(silent|mute)\\b").containsMatchIn(lower) -> "silent"
                    Regex("\\bvibrate\\b").containsMatchIn(lower) -> "vibrate"
                    Regex("\\b(ring|normal)\\b").containsMatchIn(lower) -> "ring"
                    else -> return null
                }
                "audio_control" to JSONObject().put("mode", mode)
            }
            "brightness_control" -> {
                val args = JSONObject()
                Regex("\\b(\\d{1,3})\\s*%?").find(lower)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 0..100 }?.let { args.put("level_percent", it) }
                when {
                    Regex("\\b(auto|automatic)\\b").containsMatchIn(lower) -> args.put("auto", true)
                    Regex("\\b(max|maximum|full)\\b").containsMatchIn(lower) -> args.put("level_percent", 100)
                    Regex("\\b(min|minimum|dim|low)\\b").containsMatchIn(lower) -> args.put("level_percent", 10)
                    Regex("\\b(up|increase|brighter|raise)\\b").containsMatchIn(lower) -> args.put("delta", "up")
                    Regex("\\b(down|decrease|dimmer|lower)\\b").containsMatchIn(lower) -> args.put("delta", "down")
                }
                if (args.length() == 0) return null
                "brightness_control" to args
            }
            "quick_tile_control" -> {
                val tile = Regex(
                    "\\b(?:toggle|turn\\s+(?:on|off)|enable|disable|open)\\s+(?:the\\s+)?(.+?)\\s*$",
                    RegexOption.IGNORE_CASE
                ).find(clean)?.groupValues?.get(1)?.trim() ?: return null
                "quick_tile_control" to JSONObject()
                    .put("tile", tile)
                    .put("action", if (Regex("\\boff\\b|disable").containsMatchIn(lower)) "off" else "on")
            }
            "clear_recent_apps" -> "clear_recent_apps" to JSONObject()
            "delete_alarm" -> {
                val args = JSONObject()
                if (Regex("\\b(all|every)\\b").containsMatchIn(lower)) {
                    args.put("delete_all", true)
                } else {
                    Regex("\\b(?:named|called)\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE)
                        .find(clean)?.groupValues?.get(1)?.trim()?.let { args.put("label", it) }
                }
                if (args.length() == 0) args.put("delete_all", true)
                "delete_alarm" to args
            }
            "dismiss_timer" -> "dismiss_timer" to JSONObject()
            else -> null
        }
    }

    private fun extractAfter(text: String, prefix: String, suffix: String): String? {
        var value = text.replaceFirst(Regex(prefix, RegexOption.IGNORE_CASE), "").trim()
        value = value.replace(Regex(suffix, RegexOption.IGNORE_CASE), "").trim()
        return value.trim('"', '\'', '.', ',', ' ').takeIf { it.isNotBlank() }
    }
}

