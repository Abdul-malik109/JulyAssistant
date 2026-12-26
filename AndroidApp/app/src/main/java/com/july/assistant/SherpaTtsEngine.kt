package com.july.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fast offline TTS using Sherpa-ONNX Piper VITS (no voice cloning).
 *
 * Restores the legacy `filesDir/tts_models/{en_IN,en,english}` and
 * `{ta_IN,ta,tamil}` model layout. The Sherpa `OfflineTts` instance is loaded
 * off the main thread and reused across turns. Text is synthesized sentence by
 * sentence and played through a bounded-drain [AudioTrack]. There is no Android
 * OS `TextToSpeech` fallback and no offline voice-cloning path here.
 */
class SherpaTtsEngine(private val context: Context) : TtsEngine {

    private data class ModelFiles(
        val model: File,
        val tokens: File,
        val lexicon: File?,
        val dataDir: File?
    )

    private class SynthItem(
        val samples: FloatArray? = null,
        val sampleRate: Int = 0,
        val error: String? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private val loadMutex = Mutex()
    private val synthMutex = Mutex()

    @Volatile
    private var tts: OfflineTts? = null

    @Volatile
    private var loadedKey: String = ""

    @Volatile
    private var activeTrack: AudioTrack? = null

    override fun isReady(): Boolean = missingReason() == null

    override fun statusMessage(): String = missingReason() ?: "Offline Sherpa-ONNX Piper VITS ready"

    private fun missingReason(): String? {
        if (!hasRuntime()) {
            return "Offline Sherpa-ONNX runtime is not bundled for this device. Switch to Cloud TTS API in Settings."
        }
        if (resolveModel(context, tamil = false) == null) {
            return "Offline Sherpa TTS model (~81 MB Piper VITS pack) is not downloaded yet. " +
                "Open Settings \u2192 Voice & Speech."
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
            main.post { onDone() }
            return true
        }
        val files = resolveModel(context, tamil = containsTamilText(clean))
        if (files == null) {
            onError(missingReason() ?: "Offline Sherpa TTS model is not available.")
            return false
        }
        val rawChunks = TextSplitter.splitSentences(clean)
        val chunks = buildList {
            val buf = StringBuilder()
            for (part in rawChunks) {
                val trimmed = part.trim()
                if (trimmed.isEmpty()) continue
                if (buf.isEmpty()) {
                    buf.append(trimmed)
                } else if (buf.length + 1 + trimmed.length <= SHORT_GROUP_MAX_CHARS) {
                    buf.append(' ').append(trimmed)
                } else {
                    add(buf.toString())
                    buf.clear()
                    buf.append(trimmed)
                }
            }
            if (buf.isNotEmpty()) add(buf.toString())
        }
        if (chunks.isEmpty()) {
            main.post { onDone() }
            return true
        }

        val gen = generation.incrementAndGet()
        scope.launch {
            val ready = Channel<SynthItem>(capacity = 2)
            val producer = launch(Dispatchers.IO) {
                try {
                    for (chunk in chunks) {
                        if (gen != generation.get()) break
                        var loadError: String? = null
                        val audio = synthMutex.withLock {
                            if (gen != generation.get()) return@withLock null
                            val engine = try {
                                ensureLoaded(files)
                            } catch (t: Throwable) {
                                Log.w(TAG, "Sherpa OfflineTts load failed", t)
                                loadError = "Could not load the Sherpa-ONNX Piper VITS model: " +
                                    (t.message ?: t.javaClass.simpleName)
                                null
                            } ?: return@withLock null
                            val t0 = System.currentTimeMillis()
                            val out = runCatching {
                                engine.generate(chunk, 0, SPEED)
                            }.onFailure {
                                Log.w(TAG, "Sherpa synthesis failed", it)
                                loadError = "Sherpa-ONNX synthesis failed: " +
                                    (it.message ?: it.javaClass.simpleName)
                            }.getOrNull()
                            Log.i(
                                TAG,
                                "Synthesized ${chunk.length} chars -> ${out?.samples?.size ?: 0} samples " +
                                    "in ${System.currentTimeMillis() - t0}ms (stale=${gen != generation.get()})"
                            )
                            out
                        }
                        if (gen != generation.get()) break
                        val err = loadError
                        if (err != null) {
                            ready.send(SynthItem(error = err))
                            break
                        }
                        if (audio == null || audio.samples.isEmpty()) {
                            ready.send(
                                SynthItem(error = "Sherpa-ONNX produced no audio. Verify the Piper VITS model files.")
                            )
                            break
                        }
                        val rate = audio.sampleRate.takeIf { it >= 8_000 }
                            ?: runCatching { tts?.sampleRate() ?: 0 }.getOrDefault(0)
                                .takeIf { it >= 8_000 } ?: 22_050
                        ready.send(SynthItem(samples = audio.samples, sampleRate = rate))
                    }
                } finally {
                    ready.close()
                }
            }

            var startedAny = false
            try {
                for (item in ready) {
                    if (gen != generation.get()) break
                    val err = item.error
                    if (err != null) {
                        if (gen == generation.get()) main.post { onError(err) }
                        return@launch
                    }
                    val samples = item.samples ?: continue
                    if (!startedAny) {
                        startedAny = true
                        StageTimings.markTtsStart()
                        main.post { onStart() }
                    }
                    playPcm(samples, item.sampleRate, gen)
                }
                if (gen == generation.get()) {
                    main.post { onDone() }
                }
            } finally {
                producer.cancel()
                ready.close()
            }
        }
        return true
    }

    override fun stop() {
        generation.incrementAndGet()
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.stop()
            activeTrack?.release()
        }
        activeTrack = null
    }

    /** Loads once on an IO thread and returns the cached instance on later turns. */
    private suspend fun ensureLoaded(files: ModelFiles): OfflineTts? {
        val key = "${files.model.absolutePath}|${files.tokens.absolutePath}|" +
            "${files.lexicon?.absolutePath ?: ""}|${files.dataDir?.absolutePath ?: ""}"
        tts?.let { if (loadedKey == key) return it }
        return loadMutex.withLock {
            tts?.let { if (loadedKey == key) return@withLock it }
            runCatching { tts?.release() }
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = files.model.absolutePath,
                        lexicon = files.lexicon?.absolutePath ?: "",
                        tokens = files.tokens.absolutePath,
                        dataDir = files.dataDir?.absolutePath ?: "",
                        dictDir = ""
                    ),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                ),
                ruleFsts = "",
                ruleFars = "",
                maxNumSentences = 1,
                silenceScale = 0.2f
            )
            // CRITICAL: pass null AssetManager for filesystem paths. In sherpa-onnx
            // v1.13.8 a non-null AssetManager selects newFromAsset(), which treats
            // the absolute paths above as APK assets and fails with:
            //   "You are using an absolute path ..., but assetManager is NOT set to null"
            // Passing null selects newFromFile() and reads filesDir normally.
            val loaded = OfflineTts(assetManager = null, config = config)
            tts = loaded
            loadedKey = key
            Log.i(TAG, "Loaded Sherpa-ONNX Piper VITS model ${files.model.absolutePath}")
            loaded
        }
    }

    private fun playPcm(samples: FloatArray, sampleRate: Int, gen: Int) {
        val pcm16 = ShortArray(samples.size) { i ->
            val v = samples[i]
            if (v.isNaN() || v.isInfinite()) 0
            else (v.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, pcm16.size * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        activeTrack = track
        try {
            track.write(pcm16, 0, pcm16.size)
            track.play()
            val durationMs = (pcm16.size * 1000L / sampleRate).coerceAtLeast(50L)
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + durationMs + 250L
            while (gen == generation.get() && System.currentTimeMillis() < deadline) {
                val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                val state = runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                if (head >= pcm16.size.toLong() ||
                    (System.currentTimeMillis() - startedAt > 100L && state != AudioTrack.PLAYSTATE_PLAYING)
                ) break
                Thread.sleep(15L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Sherpa AudioTrack playback interrupted", e)
        } finally {
            runCatching {
                track.stop()
                track.release()
            }
            if (activeTrack === track) activeTrack = null
        }
    }

    companion object {
        private const val TAG = "SherpaTtsEngine"
        private const val SPEED = 0.94f
        private const val SHORT_GROUP_MAX_CHARS = 120

        private val EN_DIRS = listOf("en_IN", "en", "english", "en_US")
        private val TA_DIRS = listOf("ta_IN", "ta", "tamil")

        @Volatile
        private var runtimeChecked = false

        @Volatile
        private var runtimePresent = false

        /** True when the AAR's arm64-v8a JNI runtime can be loaded on this device. */
        fun hasRuntime(): Boolean {
            if (!runtimeChecked) {
                runtimePresent = runCatching {
                    if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) return@runCatching false
                    Class.forName("com.k2fsa.sherpa.onnx.OfflineTts", true, OfflineTts::class.java.classLoader)
                    true
                }.getOrDefault(false)
                runtimeChecked = true
            }
            return runtimePresent
        }

        /** Pure candidate order shared with tests: Tamil first, then English. */
        internal fun candidateDirs(tamil: Boolean): List<String> =
            if (tamil) TA_DIRS + EN_DIRS else EN_DIRS

        private fun resolveModel(context: Context, tamil: Boolean): ModelFiles? {
            val root = ModelDownloadManager.ttsModelsRoot(context)
            for (name in candidateDirs(tamil)) {
                val dir = File(root, name)
                val model = File(dir, ModelDownloadManager.SHERPA_MODEL_FILE)
                val tokens = File(dir, ModelDownloadManager.SHERPA_TOKENS_FILE)
                if (!model.isFile || model.length() <= 0L) continue
                if (!tokens.isFile || tokens.length() <= 0L) continue
                val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }
                val espeak = File(dir, ModelDownloadManager.SHERPA_ESPEAK_DIR).takeIf {
                    it.isDirectory &&
                        File(it, "phontab").exists() &&
                        File(it, "phonindex").exists() &&
                        File(it, "phondata").exists() &&
                        File(it, "intonations").exists()
                }
                if (lexicon == null && espeak == null) continue
                return ModelFiles(model, tokens, lexicon, espeak)
            }
            return null
        }

        private fun containsTamilText(text: String): Boolean =
            text.any { ch -> ch.code in 0x0B80..0x0BFF }
    }
}
