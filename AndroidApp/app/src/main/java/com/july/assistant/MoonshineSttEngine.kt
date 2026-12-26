package com.july.assistant

import ai.moonshine.voice.MicTranscriber
import ai.moonshine.voice.TranscriptLine
import android.content.Context
import android.util.Log
import java.io.File
import java.util.function.Consumer

/**
 * Offline English streaming STT wrapper around `ai.moonshine:moonshine-voice`
 * (`ai.moonshine.voice.MicTranscriber`), loading pre-downloaded local files via
 * `loadFromFiles(...)` so it never triggers an unintended network download on
 * the main thread. Zero fallback to Android `SpeechRecognizer`.
 */
class MoonshineSttEngine(private val context: Context) {

    @Volatile
    private var transcriber: MicTranscriber? = null

    @Volatile
    private var loadedArch: String? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isStarting: Boolean = false
        private set

    @Volatile
    private var onPartialCb: ((String) -> Unit)? = null

    @Volatile
    private var onFinalCb: ((String) -> Unit)? = null

    @Volatile
    private var onErrorCb: ((String) -> Unit)? = null

    @Volatile
    private var startGeneration: Int = 0

    private val lock = Any()

    fun selectedArch(): String =
        if (AppSettings.state.value.moonshineArch == "small-streaming") {
            "small-streaming"
        } else {
            "tiny-streaming"
        }

    fun isModelDownloaded(): Boolean =
        ModelDownloadManager.isMoonshineDownloaded(context, selectedArch())

    fun statusMessage(): String {
        val arch = selectedArch()
        return if (isModelDownloaded()) {
            "Moonshine $arch ready (offline English)"
        } else {
            "Moonshine $arch not downloaded. Open Settings \u2192 AI & Voice Slots."
        }
    }

    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (isRunning || isStarting) return isRunning
        val arch = selectedArch()
        if (!isModelDownloaded()) {
            onError(statusMessage())
            return false
        }
        val modelDir: File = ModelDownloadManager.moonshineArchDir(context, arch)
        val archCode = if (arch == "small-streaming") ARCH_SMALL_STREAMING else ARCH_TINY_STREAMING
        val gen: Int
        synchronized(lock) {
            if (isRunning || isStarting) return isRunning
            isStarting = true
            gen = ++startGeneration
            onPartialCb = onPartial
            onFinalCb = onFinal
            onErrorCb = onError
        }

        var created: MicTranscriber? = null
        try {
            // Load/reuse outside the lock so stop() from the main thread never blocks
            // on disk/model loading. Generation checks discard cancelled starts.
            val existing = synchronized(lock) {
                transcriber?.takeIf { loadedArch == arch }
            }
            val instance: MicTranscriber
            if (existing != null) {
                instance = existing
            } else {
                val old = synchronized(lock) {
                    if (loadedArch != null && loadedArch != arch) {
                        val o = transcriber
                        transcriber = null
                        loadedArch = null
                        o
                    } else {
                        null
                    }
                }
                if (old != null) {
                    runCatching { old.mute(true) }
                    runCatching { old.stop() }
                    runCatching { old.close() }
                }
                val listing = modelDir.listFiles()?.joinToString { it.name }.orEmpty()
                Log.i(TAG, "Starting Moonshine arch=$arch (code=$archCode) dir=${modelDir.absolutePath} files=[$listing]")
                val t0 = System.currentTimeMillis()
                val fresh = MicTranscriber(context)
                    .language("en")
                    .modelArch(archCode)
                    .modelsFrom(modelDir)
                    .callbacksOnMainThread(true)
                    .onText(Consumer<String> { text ->
                        val clean = text.trim()
                        if (clean.isNotEmpty()) {
                            Log.i(TAG, "onText: $clean")
                            onPartialCb?.invoke(clean)
                        }
                    })
                    .onLine(Consumer<TranscriptLine> { line ->
                        val clean = extractLineText(line)
                        Log.i(TAG, "onLine: clean=$clean raw=$line")
                        if (clean.isNotEmpty()) onFinalCb?.invoke(clean)
                    })
                    .onError(Consumer<Throwable> { err ->
                        Log.w(TAG, "Moonshine stream error", err)
                        synchronized(lock) {
                            isRunning = false
                            isStarting = false
                        }
                        onErrorCb?.invoke("Moonshine STT error: ${err.message ?: err.javaClass.simpleName}")
                    })
                    .also { it.loadFromFiles(modelDir.absolutePath, archCode) }
                Log.i(TAG, "Moonshine loaded in ${System.currentTimeMillis() - t0}ms")
                created = fresh
                instance = fresh
            }
            synchronized(lock) {
                if (gen != startGeneration) {
                    created?.let { runCatching { it.close() } }
                    return false
                }
                transcriber = instance
                loadedArch = arch
                runCatching { instance.mute(false) }
                instance.start()
                isRunning = true
                isStarting = false
                Log.i(TAG, "Moonshine listening started (offline English)")
                return true
            }
        } catch (e: Throwable) {
            created?.let { runCatching { it.close() } }
            synchronized(lock) {
                if (gen == startGeneration) {
                    isStarting = false
                    isRunning = false
                }
            }
            Log.w(TAG, "Moonshine STT start failed", e)
            onError("Moonshine STT unavailable: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
    }

    private fun extractLineText(line: TranscriptLine?): String {
        if (line == null) return ""
        val byField = runCatching { line.javaClass.getField("text").get(line)?.toString() }.getOrNull()
        val byGetter = runCatching { line.javaClass.getMethod("getText").invoke(line)?.toString() }.getOrNull()
        return (byField ?: byGetter ?: line.toString()).trim()
    }

    /** Gates the microphone stream while TTS plays or during echo cooldown. */
    fun mute(muted: Boolean) {
        val current = synchronized(lock) { transcriber }
        if (current != null) {
            runCatching { current.mute(muted) }.onFailure { Log.w(TAG, "Moonshine mute failed", it) }
        }
    }

    fun stop() {
        val current: MicTranscriber?
        synchronized(lock) {
            startGeneration++
            isStarting = false
            isRunning = false
            current = transcriber
        }
        if (current != null) {
            runCatching { current.mute(true) }.onFailure { Log.w(TAG, "Moonshine mute failed", it) }
            runCatching { current.stop() }.onFailure { Log.w(TAG, "Moonshine stop failed", it) }
        }
    }

    fun release() {
        val current: MicTranscriber?
        synchronized(lock) {
            startGeneration++
            isStarting = false
            isRunning = false
            current = transcriber
            transcriber = null
            loadedArch = null
        }
        if (current != null) {
            runCatching { current.mute(true) }
            runCatching { current.stop() }
            runCatching { current.close() }
        }
    }

    companion object {
        private const val TAG = "MoonshineSttEngine"
        private const val ARCH_TINY_STREAMING = 2
        private const val ARCH_SMALL_STREAMING = 4
    }
}
