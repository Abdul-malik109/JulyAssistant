package com.july.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Groq's hosted Whisper (`whisper-large-v3-turbo`) as the primary recogniser.
 *
 * The captured segment is already 16 kHz mono 16-bit PCM, so it is wrapped in a
 * small in-memory WAV container and posted as multipart/form-data. Nothing is
 * written to disk. This understands Indian English, Tamil and Tanglish far
 * better than most OEM recognisers.
 *
 * Every failure (no key, offline, 429, server error) returns null so the caller
 * can fall back to the phone's built-in recogniser.
 */
object GroqStt {

    private const val TAG = "JulyGroqStt"
    private const val BOUNDARY = "JulyBoundary7MA4YWxkTrZu0gW"

    /** A 429/401 pauses the service briefly so every utterance does not stall. */
    @Volatile private var disabledUntil = 0L
    @Volatile private var pauseReason = ""

    fun configured(): Boolean = Brain.sttKey().isNotEmpty()

    fun enabled(): Boolean = AppSettings.state.value.sttProvider in setOf("groq", "whisper")

    fun endpoint(): String = Byok.join(Brain.sttBaseUrl(), "audio/transcriptions")

    fun model(): String {
        val configured = AppSettings.state.value.sttModel
            .ifBlank { "whisper-large-v3-turbo" }
        // The Groq default model does not exist on OpenAI's own host.
        if (configured == "whisper-large-v3-turbo" &&
            endpoint().contains("api.openai.com", ignoreCase = true)
        ) {
            return "whisper-1"
        }
        return configured
    }

    /** True when a key exists, the slot is on, we are online and not paused. */
    fun ready(context: Context): Boolean =
        enabled() && configured() &&
            System.currentTimeMillis() >= disabledUntil &&
            online(context)

    fun status(context: Context): String = when {
        !enabled() -> "Off — using the Android speech recogniser."
        !configured() -> "Add an API key to use hosted Whisper."
        System.currentTimeMillis() < disabledUntil -> "$pauseReason; using the phone."
        !online(context) -> "Offline — using the phone recogniser."
        else -> "Ready · ${model()}"
    }

    fun reset() {
        disabledUntil = 0L
        pauseReason = ""
    }

    /** Tiny 0.25 s silence upload: a clear pass/fail with latency for Settings. */
    fun probe(): String {
        val key = Brain.sttKey()
        if (key.isEmpty()) return "No key saved"
        val started = System.currentTimeMillis()
        val wav = encodeWav(ShortArray(4_000), 16_000)
        return try {
            val res = JulyHttpClient.executeText(
                url = endpoint(),
                method = "POST",
                bodyBytes = multipart(wav, "", "probe"),
                headers = mapOf(
                    "Authorization" to "Bearer $key",
                    "Content-Type" to "multipart/form-data; boundary=$BOUNDARY"
                ),
                connectTimeoutMs = 8_000,
                readTimeoutMs = 25_000
            )
            val ms = System.currentTimeMillis() - started
            when (res.code) {
                200 -> "Connected · ${model()} · ${ms}ms"
                401, 403 -> "HTTP ${res.code} · Invalid Key"
                404 -> "HTTP 404 · Model not found · ${model()}"
                429 -> "HTTP 429 · Quota Exceeded"
                else -> "HTTP ${res.code} · ${model()}"
            }
        } catch (e: Exception) {
            "No connection · ${e.message ?: "network error"}"
        }
    }

    /**
     * Transcribes one utterance. [pcm] is mono 16-bit PCM at [sampleRate].
     * Returns the lowercased text, or null when the caller should fall back.
     */
    fun transcribe(
        context: Context,
        pcm: ShortArray,
        sampleRate: Int = 16_000
    ): String? {
        if (pcm.isEmpty() || !ready(context)) return null
        val key = Brain.sttKey()
        if (key.isEmpty()) return null

        val wav = encodeWav(pcm, sampleRate)
        val language = when (AppSettings.state.value.speechLanguage) {
            "ta-IN" -> "ta"
            "en-IN" -> "en"
            else -> "" // let Whisper auto-detect Tanglish/Tamil
        }
        val prompt = "Indian English, Tamil and Tanglish commands. " +
            "Contact names may be Indian names. Short spoken assistant command."

        return try {
            val res = JulyHttpClient.executeText(
                url = endpoint(),
                method = "POST",
                bodyBytes = multipart(wav, language, prompt),
                headers = mapOf(
                    "Authorization" to "Bearer $key",
                    "Content-Type" to "multipart/form-data; boundary=$BOUNDARY"
                ),
                connectTimeoutMs = 8_000,
                readTimeoutMs = 30_000
            )
            if (res.code != 200) {
                handleFailure(res.code)
                Log.w(TAG, "HTTP ${res.code}")
                return null
            }
            val root = JSONObject(res.body)
            val text = root.optString("text").trim().lowercase(Locale.US)
            if (text.isBlank()) null else text.also {
                StageTimings.markSttEnd()
                disableCleared()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Whisper request failed (${e.javaClass.simpleName})")
            null
        }
    }

    private fun disableCleared() {
        disabledUntil = 0L
        pauseReason = ""
    }

    private fun handleFailure(code: Int) {
        val now = System.currentTimeMillis()
        when {
            code == 401 || code == 403 -> {
                disabledUntil = now + 15 * 60_000L
                pauseReason = "Groq rejected the key"
            }
            code == 429 -> {
                disabledUntil = now + 2 * 60_000L
                pauseReason = "Groq is rate-limited"
            }
            code in 500..599 -> {
                disabledUntil = now + 60_000L
                pauseReason = "Groq is unavailable"
            }
        }
    }

    private fun multipart(wav: ByteArray, language: String, prompt: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun text(name: String, value: String) {
            out.write(
                ("--$BOUNDARY\r\n" +
                    "Content-Disposition: form-data; name=\"$name\"\r\n\r\n" +
                    value + "\r\n").toByteArray(Charsets.UTF_8)
            )
        }
        text("model", model())
        if (language.isNotBlank()) text("language", language)
        text("response_format", "json")
        text("temperature", "0")
        text("prompt", prompt)
        out.write(
            ("--$BOUNDARY\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        out.write(wav)
        out.write("\r\n--$BOUNDARY--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    /**
     * Wraps 16-bit little-endian mono PCM in a RIFF/WAVE container. Pure Kotlin
     * so it can be unit-tested without Android.
     */
    fun encodeWav(pcm: ShortArray, sampleRate: Int = 16_000): ByteArray {
        val dataSize = pcm.size * 2
        val out = ByteArray(44 + dataSize)
        fun le32(value: Int, at: Int) {
            out[at] = (value and 0xff).toByte()
            out[at + 1] = ((value shr 8) and 0xff).toByte()
            out[at + 2] = ((value shr 16) and 0xff).toByte()
            out[at + 3] = ((value shr 24) and 0xff).toByte()
        }
        fun le16(value: Int, at: Int) {
            out[at] = (value and 0xff).toByte()
            out[at + 1] = ((value shr 8) and 0xff).toByte()
        }
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        le32(36 + dataSize, 4)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        le32(16, 16)              // fmt chunk size
        le16(1, 20)               // PCM
        le16(1, 22)               // mono
        le32(sampleRate, 24)
        le32(sampleRate * 2, 28)  // byte rate
        le16(2, 32)               // block align
        le16(16, 34)              // bits per sample
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        le32(dataSize, 40)
        var i = 44
        for (sample in pcm) {
            out[i++] = (sample.toInt() and 0xff).toByte()
            out[i++] = ((sample.toInt() shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun online(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)
}
