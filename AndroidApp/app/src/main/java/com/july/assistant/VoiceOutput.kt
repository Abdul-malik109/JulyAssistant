package com.july.assistant

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Natural Indian English and Tamil speech without a network or a subscription.
 *
 * The preferred engine is Sherpa-ONNX VITS. The runtime is intentionally loaded
 * through reflection: the AAR is an optional build dependency, so the app still
 * compiles and runs (on Android's own voice) when it is absent.
 *
 * Drop the Sherpa-ONNX AAR into `AndroidApp/app/libs/` and the VITS model files
 * into these folders, then rebuild:
 *
 *   filesDir/tts_models/en_IN/  model.onnx  tokens.txt  [lexicon.txt] [espeak-ng-data/]
 *   filesDir/tts_models/ta_IN/  model.onnx  tokens.txt  [lexicon.txt] [espeak-ng-data/]
 *
 * The model folder can also be named `en` / `ta`. Anything missing, unsupported
 * or slow falls through to the phone's female `en-IN` / `ta-IN` voice, which is
 * handled by [AssistantService].
 *
 * Only the sentence being spoken is processed, entirely on the device.
 */
object VoiceOutput {

    private const val TAG = "JulyVoiceOutput"

    /** Slightly slower than the model default sounds calmer and clearer. */
    private const val RATE = 0.88f

    private val generation = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private var player: MediaPlayer? = null

    private data class ModelFiles(
        val model: File,
        val tokens: File,
        val lexicon: File?,
        val dataDir: File?
    )

    /**
     * The Sherpa classes only exist when the optional AAR is on the classpath.
     * Cached because Class.forName is not free and this is called per sentence.
     */
    @Volatile private var bridgeChecked = false
    @Volatile private var bridgePresent = false

    fun engineAvailable(): Boolean {
        if (!bridgeChecked) {
            bridgePresent = runCatching {
                Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
                Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
                true
            }.getOrDefault(false)
            bridgeChecked = true
        }
        return bridgePresent
    }

    /** True when this language has a usable local model and the runtime exists. */
    fun ready(context: Context, tamil: Boolean): Boolean =
        engineAvailable() && resolve(context, tamil) != null

    fun status(context: Context): String = when {
        !engineAvailable() ->
            "Sherpa runtime not bundled — using the phone's female voice."
        resolve(context, false) == null && resolve(context, true) == null ->
            "No VITS models found in tts_models/en_IN or ta_IN — using the phone voice."
        resolve(context, false) != null && resolve(context, true) != null ->
            "Ready · English India and Tamil, on the device."
        resolve(context, false) != null ->
            "Ready · English India. Tamil uses the phone voice."
        else ->
            "Ready · Tamil. English uses the phone voice."
    }

    /** Stops playback and invalidates any synthesis still in flight. */
    fun stop() {
        generation.incrementAndGet()
        main.post {
            runCatching {
                player?.stop()
                player?.release()
            }
            player = null
        }
    }

    /**
     * Speaks [text] with the local model. Returns false when no model is usable
     * so the caller can use Android TTS directly. [onDone] and [onFailure] are
     * always delivered on the main thread.
     */
    fun speak(
        context: Context,
        text: String,
        tamil: Boolean,
        onDone: () -> Unit,
        onFailure: () -> Unit
    ): Boolean {
        val files = resolve(context, tamil) ?: return false
        if (text.isBlank()) return false
        val gen = generation.incrementAndGet()
        exec.execute {
            val wav = runCatching { synthesize(context, files, text) }
                .onFailure { Log.w(TAG, "Synthesis failed", it) }
                .getOrNull()
            if (wav == null) {
                main.post { if (gen == generation.get()) onFailure() }
                return@execute
            }
            main.post {
                if (gen != generation.get()) {
                    wav.delete()
                    return@post
                }
                play(wav, gen, onDone, onFailure)
            }
        }
        return true
    }

    // ------------------------------------------------------------------ playback

    private fun play(file: File, gen: Int, onDone: () -> Unit, onFailure: () -> Unit) {
        stopPlayer()
        val media = MediaPlayer()
        player = media
        try {
            media.setDataSource(file.absolutePath)
            media.setOnCompletionListener {
                if (gen == generation.get()) cleanup(file)
                onDone()
            }
            media.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaPlayer error $what/$extra")
                if (gen == generation.get()) cleanup(file)
                onFailure()
                true
            }
            media.prepare()
            media.start()
        } catch (e: Exception) {
            Log.w(TAG, "Cannot play synthesised audio", e)
            cleanup(file)
            onFailure()
        }
    }

    private fun cleanup(file: File) {
        stopPlayer()
        file.delete()
    }

    private fun stopPlayer() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
    }

    // ------------------------------------------------------------------ synthesis

    private fun resolve(context: Context, tamil: Boolean): ModelFiles? {
        val root = File(context.filesDir, "tts_models")
        val names = if (tamil) listOf("ta_IN", "ta", "tamil") else listOf("en_IN", "en", "english")
        for (name in names) {
            val dir = File(root, name)
            if (!dir.isDirectory) continue
            val model = dir.listFiles { f ->
                f.isFile && f.name.endsWith(".onnx")
            }?.minByOrNull { it.length() } ?: continue
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile } ?: continue
            val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
            return ModelFiles(model, tokens, lexicon, dataDir)
        }
        return null
    }

    /**
     * Builds the Sherpa configuration through reflection, generates the samples
     * and writes a temporary WAV. Any API mismatch throws and the caller falls
     * back to the phone voice, so a future AAR cannot crash the assistant.
     */
    private fun synthesize(context: Context, files: ModelFiles, text: String): File? {
        val vitsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
        val modelCfgCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
        val ttsCfgCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
        val ttsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")

        val vits = buildVits(vitsCls, files)
        val modelCfg = buildModelConfig(modelCfgCls, vitsCls, vits)
        val ttsCfg = buildTtsConfig(ttsCfgCls, modelCfgCls, modelCfg)
        val tts = instantiateTts(ttsCls, ttsCfg)
        try {
            val audio = ttsCls.getMethod(
                "generate",
                String::class.java,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            ).invoke(tts, text, 0, RATE)
            val samples = audio.javaClass.getMethod("getSamples")
                .invoke(audio) as? FloatArray ?: return null
            val rate = audio.javaClass.getMethod("getSampleRate")
                .invoke(audio) as? Int ?: 22_050
            if (samples.isEmpty()) return null
            return writeWav(context, samples, rate)
        } finally {
            runCatching { ttsCls.getMethod("free").invoke(tts) }
            runCatching { ttsCls.getMethod("release").invoke(tts) }
        }
    }

    private fun buildVits(cls: Class<*>, files: ModelFiles): Any {
        // Current API: model, lexicon, tokens, dataDir, dictDir, 3 floats.
        // Older builds had fewer fields; fill by type and position.
        val ctor = cls.constructors
            .filterNot { it.isSynthetic }
            .sortedByDescending { it.parameterCount }
            .firstOrNull { c ->
                c.parameterTypes.count { it == String::class.java } >= 3 &&
                    c.parameterTypes.none { it == cls }
            } ?: error("No usable VITS constructor")
        val strings = ArrayDeque(
            listOf(
                files.model.absolutePath,
                files.lexicon?.absolutePath ?: "",
                files.tokens.absolutePath,
                files.dataDir?.absolutePath ?: "",
                ""
            )
        )
        val floats = ArrayDeque(listOf(0.667f, 0.8f, 1.0f))
        val args: Array<Any?> = ctor.parameterTypes.map { type ->
            when {
                type == String::class.java -> strings.removeFirstOrNull() ?: ""
                type == Float::class.javaPrimitiveType -> floats.removeFirstOrNull() ?: 1.0f
                type == Int::class.javaPrimitiveType -> 0
                type == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()
        return ctor.newInstance(*args)
    }

    private fun buildModelConfig(cls: Class<*>, vitsCls: Class<*>, vits: Any): Any {
        val ctor = cls.constructors
            .filterNot { it.isSynthetic }
            .sortedByDescending { it.parameterCount }
            .firstOrNull { c -> c.parameterTypes.any { it == vitsCls } }
            ?: error("No usable OfflineTtsModelConfig constructor")
        val args: Array<Any?> = ctor.parameterTypes.map { type ->
            when {
                type == vitsCls -> vits
                type == String::class.java -> "cpu"
                type == Int::class.javaPrimitiveType -> 2
                type == Boolean::class.javaPrimitiveType -> false
                // Other model families (matcha/kokoro/...) are left at defaults.
                type.isInterface || !type.isPrimitive -> instantiateEmpty(type)
                else -> null
            }
        }.toTypedArray()
        return ctor.newInstance(*args)
    }

    /** Best-effort empty instance of an optional config data class. */
    private fun instantiateEmpty(type: Class<*>): Any? {
        runCatching { type.getDeclaredConstructor().newInstance() }
            .getOrNull()?.let { return it }
        val ctor = type.constructors
            .filterNot { it.isSynthetic }
            .minByOrNull { it.parameterCount } ?: return null
        val args: Array<Any?> = ctor.parameterTypes.map { param ->
            when {
                param == String::class.java -> ""
                param == Int::class.javaPrimitiveType -> 0
                param == Long::class.javaPrimitiveType -> 0L
                param == Float::class.javaPrimitiveType -> 0f
                param == Double::class.javaPrimitiveType -> 0.0
                param == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()
        return runCatching { ctor.newInstance(*args) }.getOrNull()
    }

    private fun buildTtsConfig(cls: Class<*>, modelCfgCls: Class<*>, modelCfg: Any): Any {
        val ctor = cls.constructors
            .filterNot { it.isSynthetic }
            .sortedByDescending { it.parameterCount }
            .firstOrNull { c -> c.parameterTypes.any { it == modelCfgCls } }
            ?: error("No usable OfflineTtsConfig constructor")
        val args: Array<Any?> = ctor.parameterTypes.map { type ->
            when {
                type == modelCfgCls -> modelCfg
                type == String::class.java -> ""
                type == Int::class.javaPrimitiveType -> 1
                type == Float::class.javaPrimitiveType -> 0.2f
                type == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()
        return ctor.newInstance(*args)
    }

    private fun instantiateTts(cls: Class<*>, config: Any): Any {
        val two = cls.constructors.firstOrNull {
            it.parameterCount == 2 && it.parameterTypes[1].isInstance(config)
        }
        if (two != null) return two.newInstance(null, config)
        val one = cls.constructors.firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0].isInstance(config)
        } ?: error("No usable OfflineTts constructor")
        return one.newInstance(config)
    }

    // ------------------------------------------------------------------ WAV

    /** 16-bit mono WAV; the phone voice is 16-bit, so this needs no extra codec. */
    private fun writeWav(context: Context, samples: FloatArray, sampleRate: Int): File {
        val dataSize = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * 2)
        buffer.putShort(2)
        buffer.putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        for (sample in samples) {
            val clamped = sample.coerceIn(-1f, 1f)
            buffer.putShort((clamped * 32767f).toInt().toShort())
        }
        val dir = File(context.cacheDir, "tts").apply { mkdirs() }
        val file = File(dir, "july-${System.nanoTime()}.wav")
        file.writeBytes(buffer.array())
        return file
    }
}
