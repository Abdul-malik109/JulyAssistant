package com.july.assistant

/**
 * Pure automation decisions, kept out of Android code so they can be unit
 * tested on the JVM.
 */
object MusicRouting {

    const val DEFAULT_APP = "Echo Music"

    /**
     * An explicitly named app always wins. Otherwise the user's configured
     * default is used, falling back to Echo Music.
     */
    fun targetApp(explicit: String?, configured: String?): String {
        val named = explicit?.trim().orEmpty()
        if (named.isNotEmpty()) return named
        val configuredName = configured?.trim().orEmpty()
        return configuredName.ifEmpty { DEFAULT_APP }
    }
}

/**
 * State for the voice-recorder handoff.
 *
 * July pauses its microphone the moment an external recorder starts and only
 * resumes when the recording stops (no active recordings) or the user leaves
 * the recorder app. A short grace period prevents the transient launcher screen
 * from ending the handoff immediately after launch.
 */
object RecorderGate {

    const val GRACE_MS = 2_500L
    const val STOP_GRACE_MS = 3_000L

    fun shouldResumeAfterLeave(
        paused: Boolean,
        foregroundSeen: Boolean,
        foregroundPackage: String?,
        recorderPackage: String?,
        elapsedMs: Long
    ): Boolean {
        if (!paused || !foregroundSeen) return false
        if (elapsedMs < GRACE_MS) return false
        if (recorderPackage.isNullOrBlank()) return false
        return foregroundPackage != recorderPackage
    }

    fun shouldResumeAfterStop(
        paused: Boolean,
        activeRecordings: Int,
        elapsedMs: Long
    ): Boolean = paused && activeRecordings == 0 && elapsedMs > STOP_GRACE_MS
}

/**
 * Natural English names for internal snake_case tile identifiers. July must
 * never speak "battery underscore saver" out loud.
 */
object SpokenLabels {

    private val TILES = mapOf(
        "battery_saver" to "battery saver",
        "power_saving" to "battery saver",
        "dark_mode" to "dark mode",
        "dark_theme" to "dark mode",
        "auto_rotate" to "auto-rotate",
        "mobile_data" to "mobile data",
        "airplane_mode" to "airplane mode",
        "flight_mode" to "airplane mode",
        "night_light" to "night light",
        "screen_timeout" to "screen timeout",
        "do_not_disturb" to "Do Not Disturb",
        "wi_fi" to "Wi-Fi",
        "wifi" to "Wi-Fi",
        "nfc" to "NFC",
        "gps" to "location"
    )

    fun tile(raw: String?): String {
        val key = raw?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return ""
        return TILES[key] ?: key.replace('_', ' ').trim()
    }
}

/**
 * Extracts one or more app names from "clear Settings and Drive from recent
 * apps". Returns null when the sentence is not a recents command and an empty
 * list when it means "clear every recent app".
 */
object RecentApps {

    private val CLEAR = Regex(
        "\\b(?:close|clear|remove|dismiss|kill)\\s+(?:the\\s+)?(.+?)\\s+" +
            "(?:from\\s+|in\\s+|out\\s+of\\s+)?(?:recent\\s+apps?|recents?|recent\\s+tasks?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val ALL = setOf("all", "everything", "every app", "all apps", "every app")
    private val APP_SUFFIX = Regex(
        "\\s+(?:app|application|apps|applications)$",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT = Regex("\\s*(?:,|\\band\\b|&)\\s*", RegexOption.IGNORE_CASE)

    fun parse(text: String): List<String>? {
        val raw = CLEAR.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val cleaned = raw.replace(APP_SUFFIX, "").trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.lowercase() in ALL) return emptyList()
        val names = SPLIT.split(cleaned)
            .map { it.replace(APP_SUFFIX, "").trim() }
            .filter { it.isNotEmpty() }
        return names.ifEmpty { null }
    }
}
