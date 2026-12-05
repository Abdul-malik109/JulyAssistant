package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class GroqSttTest {

    @Test
    fun wavHeaderIsValid16kMonoPcm() {
        val wav = GroqStt.encodeWav(ShortArray(8), 16_000)
        assertEquals(44 + 8 * 2, wav.size)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("fmt ", String(wav.copyOfRange(12, 16), Charsets.US_ASCII))
        assertEquals("data", String(wav.copyOfRange(36, 40), Charsets.US_ASCII))
        assertEquals(1, le16(wav, 22))   // mono
        assertEquals(16_000, le32(wav, 24))
        assertEquals(32_000, le32(wav, 28)) // byte rate
        assertEquals(16, le16(wav, 34))  // bits per sample
    }

    @Test
    fun samplesAreLittleEndian() {
        val wav = GroqStt.encodeWav(shortArrayOf(1, -1), 16_000)
        assertEquals(1, le16(wav, 44))
        assertEquals(0xFFFF, le16(wav, 46))
    }

    @Test
    fun emptyAudioStillHasHeader() {
        val wav = GroqStt.encodeWav(ShortArray(0), 16_000)
        assertEquals(44, wav.size)
        assertEquals(0, le32(wav, 40))
    }

    private fun le16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun le32(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or
            ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or
            ((bytes[at + 3].toInt() and 0xff) shl 24)
}
