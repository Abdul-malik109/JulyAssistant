package com.july.assistant

import kotlin.math.pow
import kotlin.math.roundToInt
import java.util.Locale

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

    /**
     * Resolves the app to use when the configured default may no longer be
     * installed (for example Echo was uninstalled after Spotify was installed).
     * An explicitly named app is never replaced.
     */
    fun resolveMusicApp(
        explicit: String?,
        configured: String?,
        installed: (String) -> Boolean
    ): String {
        val named = explicit?.trim().orEmpty()
        if (named.isNotEmpty()) return named
        val configuredName = configured?.trim().orEmpty()
        if (configuredName.isNotEmpty() && installed(configuredName)) return configuredName
        for (candidate in listOf("Spotify", "YouTube Music", "Echo Music")) {
            if (candidate == configuredName) continue
            if (installed(candidate)) return candidate
        }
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
 * Normalises Google account identifiers so a spelled-out hint
 * ("d-r-e-w-m-a-x-i-n-e-7-2") and an email ("drewmaxine72@gmail.com") both
 * match the same account row.
 */
object DriveAccounts {
    private val STOP_WORDS = setOf(
        "google", "account", "switch", "to", "signed", "in", "as", "use", "gmail", "com"
    )

    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.lowercase(Locale.US)
            .replace("@gmail.com", "")
            .replace("@googlemail.com", "")
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun tokens(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lowercase(Locale.US)
            .replace("@gmail.com", " ")
            .replace("@googlemail.com", " ")
            .split(Regex("[^a-z0-9]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in STOP_WORDS }
    }

    /**
     * Scores how well [candidate] (an account label/email on the picker)
     * matches the spoken [hint]. Handles spelled-out letters, reordered names,
     * and speech-recognition phonetic slips ("drew maxin 72", "true maxine").
     */
    fun score(hint: String?, candidate: String?): Double {
        val h = normalize(hint)
        val c = normalize(candidate)
        if (h.length < 3 || c.isEmpty()) return 0.0
        if (c == h) return 1.0

        val hintDigits = h.filter { it.isDigit() }
        val candDigits = c.filter { it.isDigit() }
        if (hintDigits.isNotEmpty() && candDigits.isNotEmpty() &&
            !candDigits.contains(hintDigits) && !hintDigits.contains(candDigits)
        ) {
            // Different numeric suffix (e.g. user72 vs user99) should not collide.
            return 0.0
        }

        if (c.contains(h) || h.contains(c)) return 0.94

        // Anagram of letters ("Maxine Drew" vs "drewmaxine").
        val hintLetters = h.filter { it.isLetter() }
        val candidateLetters = c.filter { it.isLetter() }
        if (hintLetters.length >= 5 && hintLetters.length == candidateLetters.length &&
            hintLetters.toCharArray().sorted() == candidateLetters.toCharArray().sorted()
        ) {
            return 0.90
        }

        var best = maxOf(
            Names.score(candidate.orEmpty(), hint.orEmpty()),
            Names.similarity(hintLetters, candidateLetters),
            Names.phoneticSimilarity(hintLetters, candidateLetters)
        )

        val hTokens = tokens(hint).filter { it.length >= 2 }
        val cTokens = tokens(candidate).filter { it.length >= 2 }
        if (hTokens.isNotEmpty() && cTokens.isNotEmpty()) {
            val matched = hTokens.count { ht ->
                cTokens.any { ct ->
                    ct == ht || ct.contains(ht) || ht.contains(ct) ||
                        Names.similarity(ht, ct) >= 0.72 ||
                        Names.phoneticSimilarity(ht, ct) >= 0.78
                }
            }
            if (matched > 0) {
                val coverage = matched.toDouble() / hTokens.size
                // Also match joined hint against individual candidate parts or vice versa.
                best = maxOf(best, 0.58 + 0.32 * coverage)
            }
        }
        return if (best >= 0.72) best else 0.0
    }

    fun matches(hint: String?, candidate: String?): Boolean = score(hint, candidate) >= 0.72
}

/**
 * Matches a spoken playlist name against a visible playlist label, ignoring
 * case, punctuation and filler words. "my gym mix" matches "Gym Mix".
 */
object PlaylistMatch {
    private val STOP = setOf(
        "the", "a", "an", "my", "me", "playlist", "playlists", "songs", "song",
        "play", "from", "please"
    )

    private fun tokens(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(' ')
            .filter { it.length >= 2 && it !in STOP }
            .toSet()

    fun matches(spoken: String?, label: String?): Boolean {
        if (spoken.isNullOrBlank() || label.isNullOrBlank()) return false
        val a = tokens(spoken)
        val b = tokens(label)
        if (a.isEmpty() || b.isEmpty()) {
            return spoken.trim().equals(label.trim(), ignoreCase = true)
        }
        if (spoken.trim().contains(label.trim(), ignoreCase = true) ||
            label.trim().contains(spoken.trim(), ignoreCase = true)
        ) {
            return true
        }
        // Every spoken word should appear in the label (order independent).
        return a.all { token -> b.any { it == token || it.startsWith(token) || token.startsWith(it) } }
    }
}

/**
 * Android's brightness slider is perceptual (gamma-shaped), not linear. Maps a
 * human-facing 0–100 % request onto the system's 1–255 brightness scale so the
 * number July reports matches the Quick Settings slider.
 */
object BrightnessCurve {
    fun toSystem(levelPercent: Int): Int {
        val normalized = (levelPercent.coerceIn(1, 100) / 100.0).pow(0.85)
        return (normalized * 255).roundToInt().coerceIn(1, 255)
    }

    fun toPercent(systemValue: Int): Int {
        val v = systemValue.coerceIn(0, 255)
        if (v == 0) return 0
        return ((v / 255.0).pow(1.0 / 0.85) * 100.0).roundToInt().coerceIn(1, 100)
    }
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
