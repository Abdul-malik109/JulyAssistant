package com.july.assistant

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pluggable HTTPS-only BYOK Cloud TTS API engine.
 *
 * Supports:
 *   - OpenAI-compatible `POST .../v1/audio/speech` (including Groq Orpheus)
 *   - ElevenLabs `POST https://api.elevenlabs.io/v1/text-to-speech/{voice_id}`
 *   - Custom HTTPS endpoints with configurable auth header (`Authorization: Bearer`,
 *     `xi-api-key`, `X-API-Key`, etc.)
 *
 * Never falls back silently to Pocket TTS or OS TTS; surfaces exact readable
 * errors with all keys/tokens redacted via [DiagnosticLogger.redact].
 */
class CloudApiTtsEngine(private val context: Context) : TtsEngine {

    data class RequestSpec(
        val url: String,
        val headers: Map<String, String>,
        val bodyJson: String,
        val responseFormat: String
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)

    @Volatile
    private var player: MediaPlayer? = null

    @Volatile
    private var currentTmpFile: File? = null

    override fun isReady(): Boolean = missingConfigReason() == null

    override fun statusMessage(): String =
        missingConfigReason() ?: "Cloud TTS API ready"

    fun missingConfigReason(): String? {
        val s = AppSettings.state.value
        val key = ApiKeys.get("tts")
        if (key.isBlank()) return "Add your Cloud TTS API key in Settings."
        val endpoint = s.ttsBaseUrl.trim()
        if (endpoint.isEmpty()) return "Set an HTTPS Cloud TTS endpoint URL in Settings."
        if (!endpoint.startsWith("https://", ignoreCase = true)) {
            return "Cloud TTS endpoint must use HTTPS."
        }
        val preset = CloudTtsPreset.parse(s.ttsApiPreset)
        if (preset == CloudTtsPreset.ELEVENLABS) {
            if (s.ttsVoice.isBlank()) return "Enter an ElevenLabs Voice ID in Settings."
        } else {
            if (s.ttsModel.isBlank()) return "Enter a Cloud TTS Model ID in Settings."
            if (s.ttsVoice.isBlank()) return "Enter a Cloud TTS Voice ID in Settings."
        }
        return null
    }

    override fun speak(
        text: String,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onDone()
            return true
        }
        val reason = missingConfigReason()
        if (reason != null) {
            onError(reason)
            return false
        }
        val s = AppSettings.state.value
        val key = ApiKeys.get("tts")
        val spec = runCatching {
            buildRequest(
                preset = CloudTtsPreset.parse(s.ttsApiPreset),
                endpoint = s.ttsBaseUrl,
                apiKey = key,
                authHeader = s.ttsApiAuthHeader,
                modelId = s.ttsModel,
                voiceId = s.ttsVoice,
                responseFormat = s.ttsApiFormat,
                speed = s.ttsApiSpeed,
                extraHeaderName = s.ttsApiExtraHeaderName,
                extraHeaderValue = s.ttsApiExtraHeaderValue,
                text = clean
            )
        }.getOrElse { e ->
            onError(DiagnosticLogger.redact(e.message ?: "Invalid Cloud TTS configuration"))
            return false
        }

        val gen = generation.incrementAndGet()
        scope.launch {
            val result = fetchAudioToCache(context, spec)
            if (gen != generation.get()) {
                result.getOrNull()?.delete()
                return@launch
            }
            result.onSuccess { file ->
                main.post {
                    if (gen != generation.get()) {
                        file.delete()
                        return@post
                    }
                    playFile(file, gen, onStart, onDone, onError)
                }
            }.onFailure { e ->
                val redacted = DiagnosticLogger.redact(e.message ?: "Cloud TTS request failed")
                main.post { onError(redacted) }
            }
        }
        return true
    }

    /** Synthesizes a short test phrase and returns latency in ms or readable error. */
    suspend fun testVoice(sample: String = "Very well, sir. Cloud voice is working."): Result<Long> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val reason = missingConfigReason()
            if (reason != null) return@withContext Result.failure(IllegalStateException(reason))
            val s = AppSettings.state.value
            val spec = runCatching {
                buildRequest(
                    preset = CloudTtsPreset.parse(s.ttsApiPreset),
                    endpoint = s.ttsBaseUrl,
                    apiKey = ApiKeys.get("tts"),
                    authHeader = s.ttsApiAuthHeader,
                    modelId = s.ttsModel,
                    voiceId = s.ttsVoice,
                    responseFormat = s.ttsApiFormat,
                    speed = s.ttsApiSpeed,
                    extraHeaderName = s.ttsApiExtraHeaderName,
                    extraHeaderValue = s.ttsApiExtraHeaderValue,
                    text = sample
                )
            }.getOrElse { return@withContext Result.failure(it) }
            val start = System.currentTimeMillis()
            val fileResult = fetchAudioToCache(context, spec)
            val latencyMs = System.currentTimeMillis() - start
            fileResult.fold(
                onSuccess = { file ->
                    val gen = generation.incrementAndGet()
                    main.post {
                        playFile(file, gen, {}, {}, {})
                    }
                    Result.success(latencyMs)
                },
                onFailure = { e ->
                    Result.failure(IllegalStateException(DiagnosticLogger.redact(e.message)))
                }
            )
        }

    override fun stop() {
        generation.incrementAndGet()
        main.post {
            releasePlayerAndFile()
        }
    }

    private fun releasePlayerAndFile() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
        currentTmpFile?.let { runCatching { it.delete() } }
        currentTmpFile = null
    }

    private fun playFile(
        file: File,
        gen: Int,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        releasePlayerAndFile()
        currentTmpFile = file
        try {
            val mp = MediaPlayer()
            player = mp
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                if (gen == generation.get()) {
                    releasePlayerAndFile()
                    onDone()
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                releasePlayerAndFile()
                onError("Audio playback error ($what/$extra)")
                true
            }
            mp.prepare()
            mp.start()
            StageTimings.markTtsStart()
            onStart()
        } catch (e: Exception) {
            releasePlayerAndFile()
            onError(DiagnosticLogger.redact(e.message ?: "Could not play Cloud TTS audio"))
        }
    }

    private fun fetchAudioToCache(context: Context, spec: RequestSpec): Result<File> {
        var conn: HttpURLConnection? = null
        var tmp: File? = null
        return try {
            conn = JulyHttpClient.open(
                url = spec.url,
                method = "POST",
                connectTimeoutMs = 10_000,
                readTimeoutMs = 30_000,
                headers = spec.headers,
                doOutput = true
            )
            conn.outputStream.use { it.write(spec.bodyJson.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching { conn.errorStream?.bufferedReader()?.readText() }
                    .getOrNull().orEmpty()
                val hint = when (code) {
                    401, 403 -> "Invalid or rejected API key"
                    404 -> "Endpoint or voice/model not found"
                    429 -> "Rate limit reached"
                    else -> "Provider error"
                }
                val detail = DiagnosticLogger.redact(errBody.take(140))
                return Result.failure(
                    IllegalStateException("HTTP $code · $hint" + if (detail.isNotBlank()) " · $detail" else "")
                )
            }
            val dir = File(context.cacheDir, "tts_tmp").apply { mkdirs() }
            val ext = spec.responseFormat.lowercase().takeIf { it in setOf("wav", "mp3", "ogg", "flac") }
                ?: "mp3"
            tmp = File(dir, "cloud-${System.nanoTime()}.$ext")
            conn.inputStream.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                return Result.failure(IllegalStateException("Cloud TTS returned empty audio."))
            }
            Result.success(tmp)
        } catch (e: Exception) {
            tmp?.delete()
            Result.failure(
                IllegalStateException(DiagnosticLogger.redact(e.message ?: e.javaClass.simpleName))
            )
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    companion object {
        /**
         * Pure JVM-testable HTTPS request builder for OpenAI-compatible, Groq
         * Orpheus, ElevenLabs, and custom TTS endpoints.
         */
        fun buildRequest(
            preset: CloudTtsPreset,
            endpoint: String,
            apiKey: String,
            authHeader: String,
            modelId: String,
            voiceId: String,
            responseFormat: String,
            speed: Float? = null,
            extraHeaderName: String = "",
            extraHeaderValue: String = "",
            text: String
        ): RequestSpec {
            val rawUrl = endpoint.trim()
            require(rawUrl.startsWith("https://", ignoreCase = true)) {
                "Cloud TTS endpoint must use HTTPS."
            }
            require(apiKey.isNotBlank()) { "Cloud TTS API key is required." }

            val cleanHeader = authHeader.trim().ifBlank { preset.defaultAuthHeader }
            val headers = linkedMapOf(
                "Content-Type" to "application/json",
                cleanHeader to if (cleanHeader.equals("Authorization", ignoreCase = true)) {
                    "Bearer ${apiKey.trim()}"
                } else {
                    apiKey.trim()
                }
            )
            if (extraHeaderName.isNotBlank() && extraHeaderValue.isNotBlank()) {
                headers[extraHeaderName.trim()] = extraHeaderValue.trim()
            }

            val format = responseFormat.trim().lowercase().ifBlank { preset.defaultFormat }
            return if (preset == CloudTtsPreset.ELEVENLABS) {
                require(voiceId.isNotBlank()) { "ElevenLabs voice ID is required." }
                val url = if (rawUrl.contains("{voice_id}")) {
                    rawUrl.replace("{voice_id}", voiceId.trim())
                } else {
                    rawUrl.trimEnd('/') + "/" + voiceId.trim()
                }
                val body = JSONObject().put("text", text.take(2_500))
                if (modelId.isNotBlank()) body.put("model_id", modelId.trim())
                RequestSpec(url = url, headers = headers, bodyJson = body.toString(), responseFormat = "mp3")
            } else {
                require(modelId.isNotBlank()) { "Cloud TTS model ID is required." }
                require(voiceId.isNotBlank()) { "Cloud TTS voice ID is required." }
                val body = JSONObject()
                    .put("model", modelId.trim())
                    .put("input", text.take(2_500))
                    .put("voice", voiceId.trim())
                    .put("response_format", format)
                if (speed != null && speed in 0.25f..4.0f && speed != 1.0f) {
                    body.put("speed", speed.toDouble())
                }
                RequestSpec(url = rawUrl, headers = headers, bodyJson = body.toString(), responseFormat = format)
            }
        }
    }
}
