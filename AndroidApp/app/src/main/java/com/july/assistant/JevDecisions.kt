package com.july.assistant

import android.util.Log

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
