package com.july.assistant

/**
 * Pure helpers for Google Maps direction guards.
 *
 * These are deliberately free of Android types so the real-device behaviour
 * can be unit tested: July must never say "Navigating to …" when Maps is
 * actually blocked by a Location-off dialog or an empty start point.
 */
object MapsAssistant {

    /** Device Location state distilled from permission + system toggle. */
    enum class LocationStatus { ON, OFF, PERMISSION_DENIED }

    /** A Maps request paused while Location is off or unavailable. */
    data class PendingNavigation(
        val destination: String,
        val origin: String = "",
        val waitingForStart: Boolean = false
    )

    /** Outcome of evaluating a pending Maps follow-up. */
    enum class ResumeDecision { NOT_RESUME, RESUME_NOW, STAY_PAUSED }

    /** Android system Location state, with permission denial kept distinct. */
    fun locationStatus(permissionGranted: Boolean, locationEnabled: Boolean): LocationStatus =
        when {
            !permissionGranted -> LocationStatus.PERMISSION_DENIED
            locationEnabled -> LocationStatus.ON
            else -> LocationStatus.OFF
        }

    /**
     * Direct turn-by-turn navigation URI understood by Google Maps. Using
     * this intent avoids pre-fetching lat/lng: Maps itself resolves the
     * current location once system Location is on.
     */
    fun navigationUri(destination: String): String =
        "google.navigation:q=" +
            java.net.URLEncoder.encode(destination.trim(), "UTF-8").replace("+", "%20")

    private val RESUME_PATTERNS = listOf(
        Regex("\\bdone\\b"),
        Regex("\\bready\\b"),
        Regex("\\ball\\s+set\\b"),
        Regex("\\blocation\\b.*\\b(?:on|enabled|ready)\\b"),
        Regex("\\b(?:turned|switched|enabled)\\b.*\\b(?:on|location)\\b"),
        Regex("\\b(?:turn|turned)\\s+(?:it\\s+|location\\s+)?on\\b"),
        Regex("\\b(?:it'?s|its|it\\s+is)\\s+(?:on|ready)\\b"),
        Regex("^\\s*(?:yes\\s+)?on\\s*$")
    )
    private val STILL_OFF = Regex("\\b(?:off|disabled|not\\s+on)\\b")

    /** True for "done"/"location is on"/"turned it on" style resume replies. */
    fun isLocationResumePhrase(text: String): Boolean {
        val clean = text.lowercase().trim().replace(Regex("[^a-z0-9' ]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return false
        if (Regex("\\bdone\\b").containsMatchIn(clean)) return true
        if (STILL_OFF.containsMatchIn(clean)) return false
        return RESUME_PATTERNS.any { it.containsMatchIn(clean) }
    }

    /**
     * Decides whether a follow-up resumes a paused Maps request. A resume
     * phrase while Location is still off keeps the pending request paused.
     */
    fun resumeDecision(
        pending: PendingNavigation?,
        text: String,
        status: LocationStatus
    ): ResumeDecision {
        if (pending == null || pending.waitingForStart) return ResumeDecision.NOT_RESUME
        if (!isLocationResumePhrase(text)) return ResumeDecision.NOT_RESUME
        return if (status == LocationStatus.ON) ResumeDecision.RESUME_NOW
        else ResumeDecision.STAY_PAUSED
    }

    fun locationOffSpeech(destination: String, permissionDenied: Boolean = false): String =
        if (permissionDenied) {
            "I need location permission to start directions to $destination, sir. " +
                "Please allow Location access and say done."
        } else {
            "Please turn on your location and say done, sir. " +
                "I'll start the directions to $destination as soon as it's on."
        }

    fun locationStillOffSpeech(destination: String): String =
        "Location is still off, sir. Please turn on your location and say done, " +
            "and I'll start the directions to $destination."

    fun locationUnavailableSpeech(destination: String): String =
        "I couldn't get your current location, sir. Please make sure Location is on " +
            "and say done, and I'll start the directions to $destination."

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

    /** Total time July waits for a GPS/network fix before aborting directions. */
    const val GPS_TIMEOUT_MS = 5_000L

    private val CURRENT_LOCATION_WORDS = setOf(
        "current location", "my location", "current position", "my position",
        "here", "present location", "where i am", "current place", "my place"
    )

    /**
     * A missing origin (or "my location" / "current location") means Maps
     * should use the phone's live current location, never an empty start box.
     */
    fun needsCurrentLocation(origin: String?): Boolean {
        val cleaned = origin?.trim()?.lowercase()?.trim('.', ',', '!', '?') ?: return true
        if (cleaned.isEmpty()) return true
        return cleaned in CURRENT_LOCATION_WORDS
    }

    /** Poll interval while waiting for a fresh GPS/network fix. */
    fun gpsRetryDelayMs(attempt: Int): Long = when {
        attempt <= 0 -> 150L
        attempt == 1 -> 250L
        else -> 400L
    }

    /** True when the total wait has reached the 5-second GPS timeout. */
    fun gpsTimedOut(elapsedMs: Long, timeoutMs: Long = GPS_TIMEOUT_MS): Boolean =
        elapsedMs >= timeoutMs

    /** Clean spoken refusal when no location fix arrives within five seconds. */
    fun gpsTimeoutSpeech(destination: String): String =
        "I couldn't get your current location within five seconds, sir. " +
            "I've stopped directions to $destination."
}
