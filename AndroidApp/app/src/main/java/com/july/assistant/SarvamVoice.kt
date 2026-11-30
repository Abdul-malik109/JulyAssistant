package com.july.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Natural Indian English and Tamil speech from Sarvam AI.
 *
 * The app ships with only the user's own Sarvam key. Sarvam's signup credit is
 * one-time (not a recurring free tier), so this object is deliberately
 * disposable: on a quota, rate-limit or network error it pauses itself and the
 * caller immediately falls back to the phone's own female voice.
 *
 * Only the sentence being spoken is sent. Replies containing a saved phone
 * number, email or address are spoken locally by [AssistantService] instead.
 */
object SarvamVoice {

    private const val TAG = "JulySarvamVoice"
    private const val ENDPOINT = "https://api.sarvam.ai/text-to-speech"
    private const val MODEL = "bulbul:v3"
    private const val MAX_CHARS = 2_400

    private const val QUOTA_BACKOFF_MS = 6 * 60 * 60 * 1000L
    private const val RATE_BACKOFF_MS = 5 * 60 * 1000L
    private const val AUTH_BACKOFF_MS = 15 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var disabledUntil = 0L

    @Volatile
    private var pauseReason = ""

    @Volatile
    private var warned = false

    fun configured(): Boolean = ApiKeys.has("sarvam")

    /** False while a quota/rate-limit pause is active. */
    fun ready(): Boolean =
        configured() && System.currentTimeMillis() >= disabledUntil

    fun englishVoice(): String =
        AppSettings.state.value.sarvamVoiceEnglish.trim().ifBlank { "priya" }.lowercase(Locale.US)

    fun tamilVoice(): String =
        AppSettings.state.value.sarvamVoiceTamil.trim().ifBlank { "kavya" }.lowercase(Locale.US)

    /** Call after a new key is saved so a previous authentication pause is cleared. */
    fun reset() {
        disabledUntil = 0L
        pauseReason = ""
        warned = false
    }

    /**
     * Starts speaking [text]. Returns false when Sarvam is not configured or is
     * paused, so the caller can use the local engine immediately. If synthesis
     * fails later, [onFailure] is invoked on the main thread.
     */
    fun speak(
        context: Context,
        text: String,
        tamil: Boolean,
        onDone: () -> Unit,
        onFailure: () -> Unit
    ): Boolean {
        if (!ready()) return false
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val myGeneration = ++generation
        stopPlayer()
        scope.launch {
            val audio = synthesize(clean, tamil)
            if (audio == null) {
                if (myGeneration == generation) main.post { onFailure() }
                return@launch
            }
            main.post {
                if (myGeneration != generation) return@post
                val file = runCatching {
                    File(context.cacheDir, "july_sarvam.mp3").apply { writeBytes(audio) }
                }.getOrNull()
                if (file == null) {
                    onFailure()
                    return@post
                }
                runCatching {
                    player = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(file.absolutePath)
                        setOnCompletionListener {
                            stopPlayer()
                            onDone()
                        }
                        setOnErrorListener { _, _, _ ->
                            stopPlayer()
                            onFailure()
                            true
                        }
                        prepare()
                        start()
                    }
                }.onFailure {
                    Log.w(TAG, "Playback failed", it)
                    stopPlayer()
                    onFailure()
                }
            }
        }
        return true
    }

    fun stop() {
        generation++
        stopPlayer()
    }

    private fun stopPlayer() {
        val current = player
        player = null
        runCatching {
            current?.stop()
            current?.release()
        }
    }

    private fun synthesize(text: String, tamil: Boolean): ByteArray? {
        val key = ApiKeys.get("sarvam")
        if (key.isEmpty()) return null
        val body = JSONObject()
            .put("text", text.take(MAX_CHARS))
            .put("language_code", if (tamil) "ta-IN" else "en-IN")
            .put("speaker", if (tamil) tamilVoice() else englishVoice())
            .put("model", MODEL)
            .put("pace", 0.95)
            .put("pitch", 0.0)
            .put("loudness", 1.0)
            .put("temperature", 0.5)
            .put("speech_sample_rate", 22_050)
            .put("enable_preprocessing", true)
            .put("output_audio_codec", "mp3")

        var conn: HttpURLConnection? = null
        return try {
            conn = URL(ENDPOINT).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("api-subscription-key", key)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != 200) {
                val errorBody = runCatching {
                    conn.errorStream?.bufferedReader()?.readText()
                }.getOrNull()
                handleFailure(code, errorBody)
                return null
            }
            val root = JSONObject(conn.inputStream.bufferedReader().readText())
            val raw = root.optJSONArray("audios")?.optString(0).orEmpty()
            if (raw.isBlank()) {
                Log.w(TAG, "Response had no audio")
                return null
            }
            val base64 = if (raw.startsWith("data:")) raw.substringAfter(',') else raw
            runCatching { Base64.decode(base64, Base64.DEFAULT) }
                .onFailure { Log.w(TAG, "Could not decode audio", it) }
                .getOrNull()?.also {
                    warned = false
                    AssistantState.ttsWarning.value = null
                }
        } catch (e: Exception) {
            Log.w(TAG, "Sarvam synthesis failed", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun handleFailure(code: Int, body: String?) {
        val error = runCatching { JSONObject(body ?: "") }.getOrNull()
            ?.optJSONObject("error")
        val errorCode = error?.optString("code").orEmpty()
        val message = error?.optString("message").orEmpty()
        val now = System.currentTimeMillis()
        val quota = code == 402 || errorCode == "insufficient_quota_error" ||
            errorCode == "billing_service_unavailable_error"
        val rate = code == 429 || errorCode == "rate_limit_exceeded_error"
        val auth = code == 403 || errorCode == "invalid_api_key_error" ||
            errorCode == "authentication_error"

        disabledUntil = when {
            quota -> now + QUOTA_BACKOFF_MS
            rate -> now + RATE_BACKOFF_MS
            auth -> now + AUTH_BACKOFF_MS
            else -> disabledUntil
        }
        pauseReason = when {
            quota -> "Sarvam credits are finished"
            rate -> "Sarvam is rate-limited"
            auth -> "Sarvam rejected the key"
            else -> "Sarvam is unavailable"
        }
        Log.w(TAG, "Sarvam HTTP $code ($errorCode): ${message.take(160)}")

        if (!warned) {
            warned = true
            AssistantState.ttsWarning.value =
                "$pauseReason; using the phone voice for now."
        }
    }

    /** Quick settings snapshot for the UI. */
    fun status(): String = when {
        !configured() -> "No Sarvam key — the phone voice is used."
        System.currentTimeMillis() < disabledUntil -> "$pauseReason; using the phone voice."
        else -> "Ready · $MODEL · ${englishVoice()} / ${tamilVoice()}"
    }
}
