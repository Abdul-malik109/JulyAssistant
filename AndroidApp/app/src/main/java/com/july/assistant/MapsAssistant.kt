package com.july.assistant

/**
 * Pure helpers for Google Maps direction guards.
 *
 * These are deliberately free of Android types so the real-device behaviour
 * can be unit tested: July must never say "Navigating to …" when Maps is
 * actually blocked by a Location-off dialog or an empty start point.
 */
object MapsAssistant {

    private val LOCATION_OFF = listOf(
        "turn on location",
        "turn on device location",
        "to continue, turn on",
        "location accuracy",
        "enable location services",
        "location is off"
    )

    private val START_POINT = listOf(
        "choose start location",
        "choose a starting point",
        "your location",
        "starting point"
    )

    /** True when the visible screen text contains a Location-off prompt. */
    fun isLocationOff(texts: List<String>): Boolean {
        val joined = texts.joinToString(" ").lowercase().replace(Regex("\\s+"), " ")
        if (joined.isEmpty()) return false
        if (LOCATION_OFF.any { joined.contains(it) }) return true
        // A modal with "No thanks" plus "OK" is Maps' Location-off dialog.
        return joined.contains("no thanks") && Regex("\\bok\\b").containsMatchIn(joined)
    }

    /** True when the screen asks for a start location. */
    fun needsStartPoint(texts: List<String>): Boolean {
        val joined = texts.joinToString(" ").lowercase().replace(Regex("\\s+"), " ")
        return START_POINT.any { joined.contains(it) }
    }

    /** Cleans "from <place>", "my <place>" and punctuation from a spoken start point. */
    fun cleanStartPoint(spoken: String): String =
        spoken.trim()
            .replace(
                Regex("^(?:please\\s+)?(?:from|starting\\s+(?:at|from)|start\\s+(?:at|from)|i\\s+am\\s+(?:at|in))\\s+",
                    RegexOption.IGNORE_CASE),
                ""
            )
            .replace(
                Regex("^(?:the|my)\\s+", RegexOption.IGNORE_CASE),
                ""
            )
            .trim(' ', ',', '.', '!', '?', '"', '\'')
}
