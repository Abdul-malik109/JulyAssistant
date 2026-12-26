package com.july.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline multilingual Pocket TTS engine (Tamil, English, Tamil-English
 * code-mixing, and zero-shot voice cloning).
 *
 * Uses a warm in-process `llama.cpp` + `libmtmd` JNI wrapper ([NativePocketTts]),
 * streams PCM per sentence via [AudioTrack], splits text with [TextSplitter],
 * unloads weights after an idle timeout or `onTrimMemory`, and NEVER falls back
 * silently to Android system TTS.
 */
class PocketTtsEngine(private val context: Context) : TtsEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private val unloadPending = AtomicBoolean(false)
    private val synthMutex = Mutex()

    @Volatile
    private var modelLoaded = false

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var cachedSpeakerHash: Pair<String, String>? = null

    private val idleUnloadRunnable = Runnable {
        if (modelLoaded && unloadPending.compareAndSet(false, true)) {
            scope.launch {
                try {
                    synthMutex.withLock {
                        if (modelLoaded) {
                            runCatching { NativePocketTts.unload() }
                            modelLoaded = false
                            Log.d(TAG, "Pocket TTS unloaded after idle timeout")
                        }
                    }
                } finally {
                    unloadPending.set(false)
                }
            }
        }
    }

    override fun isReady(): Boolean = missingReason() == null

    override fun statusMessage(): String = missingReason() ?: "Offline Pocket TTS ready"

    fun missingReason(): String? {
        if (!NativePocketTts.isPlatformSupported()) {
            return "Offline Pocket TTS requires Android 9+. Switch to Cloud TTS API in Settings."
        }
        if (!ModelDownloadManager.isPocketTtsDownloaded(context)) {
            return "Offline Pocket TTS pack (145 MB) is not downloaded yet. Open Settings \u2192 AI & Voice Slots."
        }
        val activeVoice = VoiceProfileStore.activeVoice()
        if (activeVoice == null || !File(activeVoice.filePath).exists()) {
            return "Save or select a voice clip first in Voice Library (Pocket TTS requires a speaker clip)."
        }
        if (!NativePocketTts.ensureLibraryLoaded()) {
            return "Native Pocket TTS runtime (libjuly_tts.so) is not bundled in this build."
        }
        return null
    }

    override fun speak(
        text: String,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        val reason = missingReason()
        if (reason != null) {
            onError(reason)
            return false
        }
        val speakerPath = VoiceProfileStore.activeVoice()?.filePath ?: return false
        val cleaned = sanitizeForPocket(text)
        val chunks = TextSplitter.splitSentences(cleaned)
        if (chunks.isEmpty()) {
            onDone()
            return true
        }

        val gen = generation.incrementAndGet()
        runCatching { NativePocketTts.cancel() }
        main.removeCallbacks(idleUnloadRunnable)
        scope.launch {
            var startedAny = false
            for (chunk in chunks) {
                if (gen != generation.get()) return@launch
                var loadFailed = false
                val pcm = synthMutex.withLock {
                    if (gen != generation.get()) return@withLock null
                    if (!ensureModelLoaded()) {
                        loadFailed = true
                        return@withLock null
                    }
                    val t0 = System.currentTimeMillis()
                    val spkFile = File(speakerPath)
                    val speakerHash = speakerFileHash(spkFile)
                    Log.i(TAG, "Synthesizing ${chunk.length} chars with speaker=${spkFile.name} (${spkFile.length()} B, temp=0.3)")
                    val out = runCatching {
                        NativePocketTts.synthesize(chunk, speakerPath, 0.3f, speakerHash)
                    }.onFailure {
                        Log.w(TAG, "NativePocketTts.synthesize threw", it)
                    }.getOrNull()
                    Log.i(TAG, "Synthesize returned ${out?.size ?: -1} samples in ${System.currentTimeMillis() - t0}ms (stale=${gen != generation.get()})")
                    out
                }
                if (loadFailed) {
                    if (gen == generation.get()) {
                        main.post { onError("Could not load Pocket TTS weights from disk.") }
                    }
                    return@launch
                }
                if (gen != generation.get()) return@launch
                if (pcm == null || pcm.isEmpty()) {
                    main.post {
                        onError("Pocket TTS produced no audio. Verify the native llama.cpp runtime and speaker clip.")
                    }
                    return@launch
                }
                if (!startedAny) {
                    startedAny = true
                    StageTimings.markTtsStart()
                    main.post { onStart() }
                }
                playPcm(pcm, NativePocketTts.getSampleRate().coerceAtLeast(16_000), gen)
            }
            if (gen == generation.get()) {
                main.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
                main.post { onDone() }
            }
        }
        return true
    }

    override fun stop() {
        generation.incrementAndGet()
        runCatching { NativePocketTts.cancel() }
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.stop()
            activeTrack?.release()
        }
        activeTrack = null
    }

    /** Called from `onTrimMemory` to free ~145 MB weights under RAM pressure. */
    fun onTrimMemory() {
        stop()
        if (modelLoaded && unloadPending.compareAndSet(false, true)) {
            scope.launch {
                try {
                    synthMutex.withLock {
                        if (modelLoaded) {
                            runCatching { NativePocketTts.unload() }
                            modelLoaded = false
                            Log.d(TAG, "Pocket TTS released on memory pressure")
                        }
                    }
                } finally {
                    unloadPending.set(false)
                }
            }
        }
    }

    private fun ensureModelLoaded(): Boolean {
        if (modelLoaded) return true
        val modelFile = ModelDownloadManager.pocketModelFile(context)
        val mmprojFile = ModelDownloadManager.pocketMmprojFile(context)
        val cacheDir = VoiceProfileStore.voicesDir(context).absolutePath
        val modelId = "${modelFile.name}:${modelFile.length()}|${mmprojFile.name}:${mmprojFile.length()}"
        val ok = runCatching {
            NativePocketTts.load(modelFile.absolutePath, mmprojFile.absolutePath, cacheDir, modelId)
        }.getOrDefault(false)
        modelLoaded = ok
        return ok
    }

    /** Robust content hash of the speaker clip; used as the native disk-cache key. */
    private fun speakerFileHash(file: File): String {
        val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
        cachedSpeakerHash?.let { if (it.first == key) return it.second }
        val hex = runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
        if (hex.isNotEmpty()) cachedSpeakerHash = key to hex
        return hex
    }

    private fun sanitizeForPocket(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastSpace = false
        for (ch in raw) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                if (!lastSpace) { sb.append(' '); lastSpace = true }
            } else if (ch.isISOControl()) {
                // drop control characters that Pocket TTS cannot render
            } else if (ch.isWhitespace()) {
                if (!lastSpace) { sb.append(' '); lastSpace = true }
            } else {
                sb.append(ch)
                lastSpace = false
            }
        }
        val cleaned = sb.toString().trim()
        return if (cleaned.any { it.isLetterOrDigit() }) cleaned else ""
    }

    private fun playPcm(samples: FloatArray, sampleRate: Int, gen: Int) {
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        var sumSq = 0.0
        var nanCount = 0
        var nonZero = 0
        for (v in samples) {
            if (v.isNaN() || v.isInfinite()) { nanCount++; continue }
            if (v < minV) minV = v
            if (v > maxV) maxV = v
            sumSq += v.toDouble() * v.toDouble()
            if (v != 0f) nonZero++
        }
        val rms = if (samples.size > nanCount) Math.sqrt(sumSq / (samples.size - nanCount)) else 0.0
        Log.i(TAG, "PCM stats: n=${samples.size} sr=$sampleRate min=$minV max=$maxV rms=${"%.5f".format(rms)} nonZero=$nonZero bad=$nanCount")
        val pcm16 = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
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
            val writeRet = track.write(pcm16, 0, pcm16.size)
            Log.i(TAG, "AudioTrack state=${track.state} writeRet=$writeRet/${pcm16.size} minBuf=$minBuf")
            track.play()
            Log.i(TAG, "AudioTrack playState=${track.playState} head=${track.playbackHeadPosition}")
            val durationMs = (pcm16.size * 1000L / sampleRate).coerceAtLeast(50L)
            val deadline = System.currentTimeMillis() + durationMs + 600L
            while (gen == generation.get() && System.currentTimeMillis() < deadline) {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING &&
                    track.playbackHeadPosition >= pcm16.size
                ) break
                Thread.sleep(20L)
            }
            Log.i(TAG, "AudioTrack done playState=${track.playState} head=${track.playbackHeadPosition}/${pcm16.size}")
        } finally {
            runCatching {
                track.stop()
                track.release()
            }
            if (activeTrack === track) activeTrack = null
        }
    }

    companion object {
        private const val TAG = "PocketTtsEngine"
        private const val IDLE_UNLOAD_MS = 120_000L
    }
}