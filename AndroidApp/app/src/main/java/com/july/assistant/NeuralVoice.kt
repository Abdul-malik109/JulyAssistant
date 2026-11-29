package com.july.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional Azure neural voice.
 *
 * Azure's free tier covers roughly 500k characters per month, which is plenty for
 * a personal assistant. Tamil uses ta-IN-PallaviNeural (female) and English uses
 * en-IN-NeerjaNeural (female). If the key is missing, the quota is exhausted or
 * the network is down, the caller falls back to the phone's own TTS.
 *
 * Only the sentence about to be spoken is sent — never microphone audio, screen
 * content or profile values.
 */
object NeuralVoice {

    private const val TAG = "JulyNeuralVoice"
    private const val ENDPOINT = "https://%s.tts.speech.microsoft.com/cognitiveservices/v1"
    private const val OUTPUT = "audio-24khz-48kbitrate-mono-mp3"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var generation = 0

    fun configured(): Boolean = ApiKeys.has("azure") && region().isNotBlank()

    fun englishVoice(): String =
        AppSettings.state.value.azureVoiceEnglish.ifBlank { "en-IN-NeerjaNeural" }

    fun tamilVoice(): String =
        AppSettings.state.value.azureVoiceTamil.ifBlank { "ta-IN-PallaviNeural" }

    private fun region(): String = AppSettings.state.value.azureRegion.trim()

    /**
     * Starts speaking [text]. Returns false when Azure is not configured, so the
     * caller can use the local engine immediately. If synthesis fails later,
     * [onFailure] is invoked on the main thread.
     */
    fun speak(
        context: Context,
        text: String,
        tamil: Boolean,
        onDone: () -> Unit,
        onFailure: () -> Unit
    ): Boolean {
        if (!configured()) return false
        val myGeneration = ++generation
        stopPlayer()
        scope.launch {
            val audio = synthesize(context, text, tamil)
            if (audio == null) {
                if (myGeneration == generation) main.post { onFailure() }
                return@launch
            }
            main.post {
                if (myGeneration != generation) return@post
                val file = runCatching {
                    File(context.cacheDir, "july_voice.mp3").apply { writeBytes(audio) }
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

    private fun synthesize(context: Context, text: String, tamil: Boolean): ByteArray? {
        val key = ApiKeys.get("azure")
        val region = region()
        if (key.isEmpty() || region.isEmpty()) return null
        val voice = if (tamil) tamilVoice() else englishVoice()
        val lang = if (tamil) "ta-IN" else "en-IN"
        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val ssml = """
            <speak version="1.0" xmlns="http://www.w3.org/2001/10/synthesis"
                   xml:lang="$lang">
              <voice name="$voice">
                <prosody rate="-8%" pitch="0%">$escaped</prosody>
              </voice>
            </speak>
        """.trimIndent()

        var conn: HttpURLConnection? = null
        return try {
            conn = URL(String.format(ENDPOINT, region)).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key)
            conn.setRequestProperty("Content-Type", "application/ssml+xml")
            conn.setRequestProperty("X-Microsoft-OutputFormat", OUTPUT)
            conn.setRequestProperty("User-Agent", "JulyAssistant")
            conn.doOutput = true
            conn.outputStream.use { it.write(ssml.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) {
                val body = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                Log.w(TAG, "Azure HTTP ${conn.responseCode}: ${body?.take(160)}")
                if (conn.responseCode == 429) {
                    BrainState.lastError.value = "Azure voice limit reached"
                }
                return null
            }
            conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            Log.w(TAG, "Azure synthesis failed", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Quick settings snapshot for the UI. */
    fun status(): String = when {
        !ApiKeys.has("azure") -> "No Azure key"
        region().isBlank() -> "Add the Azure region"
        else -> "Ready · ${tamilVoice()}"
    }

    @Suppress("unused")
    private fun unusedPlaceholder() = Unit
}
