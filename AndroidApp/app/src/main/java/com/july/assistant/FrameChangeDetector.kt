package com.july.assistant

/**
 * Lightweight changed-frame-only detector for screen checks and vision calls.
 *
 * Samples bytes across the JPEG frame (or hashes the screen text snapshot) so
 * unchanged screens skip redundant Jev/vision network calls on 4 GB RAM devices.
 */
class FrameChangeDetector {

    @Volatile
    private var lastSignature: Long = 0L

    @Volatile
    private var hasSeenFrame: Boolean = false

    fun hasChanged(frameBytes: ByteArray): Boolean {
        val sig = fingerprint(frameBytes)
        val changed = !hasSeenFrame || sig != lastSignature
        hasSeenFrame = true
        lastSignature = sig
        return changed
    }

    fun hasTextChanged(screenText: String): Boolean {
        val sig = screenText.hashCode().toLong()
        val changed = !hasSeenFrame || sig != lastSignature
        hasSeenFrame = true
        lastSignature = sig
        return changed
    }

    fun reset() {
        hasSeenFrame = false
        lastSignature = 0L
    }

    companion object {
        /** Fast FNV-1a style sampling hash (max ~128 samples, zero allocations). */
        fun fingerprint(bytes: ByteArray): Long {
            if (bytes.isEmpty()) return 0L
            val step = (bytes.size / 128).coerceAtLeast(1)
            var hash = -0x340d631b7bdddcdbL
            var i = 0
            while (i < bytes.size) {
                hash = (hash xor (bytes[i].toLong() and 0xFFL)) * 0x100000001b3L
                i += step
            }
            hash = (hash xor bytes.size.toLong()) * 0x100000001b3L
            return hash
        }
    }
}
