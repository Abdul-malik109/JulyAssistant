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
