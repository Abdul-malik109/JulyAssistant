package com.july.assistant

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared HTTPS-only on-demand model downloader for:
 *   - Moonshine Voice (`tiny-streaming` / `small-streaming`) under `filesDir/models/moonshine/<arch>/`
 *   - Sherpa-ONNX Piper VITS English pack (~81 MB) under the legacy
 *     `filesDir/tts_models/en_IN/` layout (`model.onnx`, `tokens.txt`, `espeak-ng-data/`)
 *   - Multilingual Pocket TTS (`pocket-tts-multilingual-q8_0.gguf` + `mmproj-pocket-tts-multilingual-f32.gguf` = 145 MB)
 *     under `filesDir/models/pocket-tts/` (legacy, kept for existing downloads)
 *
 * Uses temp file + atomic rename, disk space guard, SHA-256 verification, and
 * one-tap delete. Zero model weights are ever bundled in the APK or git repo.
 */
object ModelDownloadManager {

    const val POCKET_DIR_NAME = "pocket-tts"
    const val POCKET_MODEL_FILE = "pocket-tts-multilingual-q8_0.gguf"
    const val POCKET_MMPROJ_FILE = "mmproj-pocket-tts-multilingual-f32.gguf"

    const val POCKET_BASE_URL =
        "https://huggingface.co/codebucketsolutions/pocket-tts-multilingual-GGUF/resolve/main"

    const val MOONSHINE_DIR_NAME = "moonshine"
    const val MOONSHINE_CDN_BASE = "https://download.moonshine.ai/model"
    const val MOONSHINE_PIN = "quantized_26_11_02"

    const val SHERPA_TTS_ROOT = "tts_models"
    const val SHERPA_EN_DIR = "en_IN"
    const val SHERPA_MODEL_FILE = "model.onnx"
    const val SHERPA_TOKENS_FILE = "tokens.txt"
    const val SHERPA_ESPEAK_DIR = "espeak-ng-data"

    val sherpaTtsSpecs: List<ModelFileSpec> get() = SherpaModelSpecs.EN_SPECS

    data class ModelFileSpec(
        val url: String,
        val fileName: String,
        val expectedBytes: Long,
        val sha256: String? = null
    )

    data class DownloadState(
        val activeId: String? = null,
        val progress: Float = 0f,
        val message: String = "",
        val error: String? = null
    )

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state

    private val cancelRequested = AtomicBoolean(false)

    val pocketTtsSpecs: List<ModelFileSpec> = listOf(
        ModelFileSpec(
            url = "$POCKET_BASE_URL/$POCKET_MODEL_FILE",
            fileName = POCKET_MODEL_FILE,
            expectedBytes = 85_021_280L,
            sha256 = "aeb97c8954f5d70d468d98cb79f85c67bb501ebc2be37cc49e3249a07b815914"
        ),
        ModelFileSpec(
            url = "$POCKET_BASE_URL/$POCKET_MMPROJ_FILE",
            fileName = POCKET_MMPROJ_FILE,
            expectedBytes = 59_858_624L,
            sha256 = "c3f83ceded12c58c3a921bea7d3e9e377987360e8ca6cfbb6caf9f1ecbf31d8f"
        )
    )

    fun moonshineSpecs(arch: String): List<ModelFileSpec> = when (arch) {
        "small-streaming" -> {
            val base = "$MOONSHINE_CDN_BASE/small-streaming-en/$MOONSHINE_PIN"
            listOf(
                ModelFileSpec("$base/adapter.ort", "adapter.ort", 2_870_320L, "100d4806a3ba19b739fa9ae5c952e4d5267983090eea4a085e08d3e0bfd6875b"),
                ModelFileSpec("$base/cross_kv.ort", "cross_kv.ort", 5_356_496L, "aa0ed033b7065ef744c36dce00228c708b43f2f2410e8ec782a960105c8595f7"),
                ModelFileSpec("$base/decoder_kv.ort", "decoder_kv.ort", 82_043_616L, "e4fae3869851b861177b5e1619c77ec9262365b2747ec322298d11753e88b38d"),
                ModelFileSpec("$base/decoder_kv_with_attention.ort", "decoder_kv_with_attention.ort", 81_926_592L, "c0ddf4a1435752da090b7b7600db416c8e214ff605c4da1fc0bfbdd4b5765c2e"),
                ModelFileSpec("$base/encoder.ort", "encoder.ort", 44_148_536L, "f61486dc7b017cee99196366dcc977a173f45f2f387b0b7977695d0f0565d234"),
                ModelFileSpec("$base/frontend.model.ort", "frontend.model.ort", 26_992L, "4a8d5ef7e99a5e3011dbf09ffac4176056587f2aec20f885d606b9f55fbed408"),
                ModelFileSpec("$base/frontend.weights.ort", "frontend.weights.ort", 7_769_416L, "5379f3dfebe849c6cbacf84f0aa7441956f9572efe1720d44aa267e7dff93056"),
                ModelFileSpec("$base/streaming_config.json", "streaming_config.json", 512L, "26f02b6afb22d60871a5efd85c3d38e569cc0ddb6c5eb6e93d3260152ae8a47a"),
                ModelFileSpec("$base/tokenizer.bin", "tokenizer.bin", 249_974L, "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d")
            )
        }
        else -> {
            val base = "$MOONSHINE_CDN_BASE/tiny-streaming-en/$MOONSHINE_PIN"
            listOf(
                ModelFileSpec("$base/adapter.ort", "adapter.ort", 1_319_616L, "c5f9f7cc98c27a965d8e200816f7e5c07b892712bb30cf07444bbde4ffd38199"),
                ModelFileSpec("$base/cross_kv.ort", "cross_kv.ort", 1_287_504L, "5f68900da4ea20f40fbe67bbec36399f0d47faedbd7198b29abd9dc5f472ef9f"),
                ModelFileSpec("$base/decoder_kv.ort", "decoder_kv.ort", 32_748_720L, "6564f2c9a19de44195a53e336e07d05108f14babab57105d623bb68b79572d75"),
                ModelFileSpec("$base/decoder_kv_with_attention.ort", "decoder_kv_with_attention.ort", 32_676_624L, "24181780a1cec49516390213fd3cb10261d8dbc0efd52f36bd51b2ae001e761c"),
                ModelFileSpec("$base/encoder.ort", "encoder.ort", 7_675_392L, "617e403b2aae48f2474e0b148bf835deb9510bc8692efeabfe27203959a3256e"),
                ModelFileSpec("$base/frontend.model.ort", "frontend.model.ort", 23_392L, "5662679f0e5758646d8eade3bc4b5d9ebda875feb6e696c0cc5f1a08fea2219e"),
                ModelFileSpec("$base/frontend.weights.ort", "frontend.weights.ort", 2_093_416L, "55c91d7efab9f7506d7d753131cba72145ff016be3447319fe414a31e13f25b4"),
                ModelFileSpec("$base/streaming_config.json", "streaming_config.json", 509L, "74fe5ddebd63b17caf59e8a3b18c17547ff7bce1642050edbb1c3962674f8950"),
                ModelFileSpec("$base/tokenizer.bin", "tokenizer.bin", 249_974L, "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d")
            )
        }
    }

    fun moonshinePackSizeMb(arch: String): Long =
        moonshineSpecs(arch).sumOf { it.expectedBytes } / (1024L * 1024L)

    fun modelsRoot(context: Context): File =
        File(context.applicationContext.filesDir, "models").apply { mkdirs() }

    /** Legacy Sherpa-ONNX model root: `filesDir/tts_models/`. */
    fun ttsModelsRoot(context: Context): File =
        File(context.applicationContext.filesDir, SHERPA_TTS_ROOT)

    /** Download target for the English Piper VITS pack (`tts_models/en_IN/`). */
    fun sherpaEnglishDir(context: Context): File =
        File(ttsModelsRoot(context), SHERPA_EN_DIR).apply { mkdirs() }

    fun sherpaPackSizeMb(): Long =
        SherpaModelSpecs.EN_SPECS.sumOf { it.expectedBytes } / (1024L * 1024L)

    fun isSherpaTtsDownloaded(context: Context): Boolean {
        val dir = File(ttsModelsRoot(context), SHERPA_EN_DIR)
        val model = File(dir, SHERPA_MODEL_FILE)
        val tokens = File(dir, SHERPA_TOKENS_FILE)
        val espeak = File(dir, SHERPA_ESPEAK_DIR)
        return model.exists() && model.length() > 10L * 1024L * 1024L &&
            tokens.exists() && tokens.length() > 0L &&
            File(espeak, "en_dict").exists() &&
            File(espeak, "phontab").exists() &&
            File(espeak, "phondata").exists() &&
            File(espeak, "phonindex").exists() &&
            File(espeak, "intonations").exists()
    }

    fun sherpaTtsSizeMb(context: Context): Long {
        val dir = File(ttsModelsRoot(context), SHERPA_EN_DIR)
        return if (!dir.exists()) 0L else dir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() } / (1024L * 1024L)
    }

    fun deleteSherpaTts(context: Context): Boolean {
        val dir = File(ttsModelsRoot(context), SHERPA_EN_DIR)
        val ok = !dir.exists() || dir.deleteRecursively()
        _state.value = DownloadState(message = "Offline Sherpa TTS deleted.")
        return ok
    }

    fun pocketDir(context: Context): File =
        File(modelsRoot(context), POCKET_DIR_NAME).apply { mkdirs() }

    fun pocketModelFile(context: Context): File = File(pocketDir(context), POCKET_MODEL_FILE)
    fun pocketMmprojFile(context: Context): File = File(pocketDir(context), POCKET_MMPROJ_FILE)

    fun isPocketTtsDownloaded(context: Context): Boolean =
        pocketModelFile(context).let { it.exists() && it.length() > 10L * 1024L * 1024L } &&
            pocketMmprojFile(context).let { it.exists() && it.length() > 10L * 1024L * 1024L }

    fun pocketTtsSizeMb(context: Context): Long {
        val bytes = (if (pocketModelFile(context).exists()) pocketModelFile(context).length() else 0L) +
            (if (pocketMmprojFile(context).exists()) pocketMmprojFile(context).length() else 0L)
        return bytes / (1024L * 1024L)
    }

    fun deletePocketTts(context: Context): Boolean {
        val dir = pocketDir(context)
        val ok = dir.deleteRecursively()
        _state.value = DownloadState(message = "Offline Pocket TTS deleted.")
        return ok
    }

    fun moonshineArchDir(context: Context, arch: String): File {
        val safe = if (arch == "small-streaming") "small-streaming" else "tiny-streaming"
        return File(File(modelsRoot(context), MOONSHINE_DIR_NAME), safe).apply { mkdirs() }
    }

    fun isMoonshineDownloaded(context: Context, arch: String): Boolean {
        val dir = moonshineArchDir(context, arch)
        return moonshineSpecs(arch).all { spec ->
            File(dir, spec.fileName).let { it.exists() && it.length() == spec.expectedBytes }
        }
    }

    fun deleteMoonshine(context: Context, arch: String): Boolean {
        val ok = moonshineArchDir(context, arch).deleteRecursively()
        _state.value = DownloadState(message = "Moonshine $arch deleted.")
        return ok
    }

    fun cancel() {
        cancelRequested.set(true)
    }

    /** Downloads a set of HTTPS model files atomically with SHA-256 verification. */
    suspend fun downloadPack(
        context: Context,
        packId: String,
        targetDir: File,
        specs: List<ModelFileSpec>
    ): Result<Map<String, String>> = withContext(Dispatchers.IO) {
        cancelRequested.set(false)
        targetDir.mkdirs()

        val totalExpected = specs.sumOf { it.expectedBytes.coerceAtLeast(1L) }
        val freeBytes = availableBytes(targetDir)
        val required = (totalExpected * 1.15).toLong()
        if (freeBytes in 1L until required) {
            val needMb = required / (1024L * 1024L)
            val freeMb = freeBytes / (1024L * 1024L)
            val msg = "Not enough storage: need ~${needMb} MB free (have ${freeMb} MB)."
            _state.value = DownloadState(error = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val digests = linkedMapOf<String, String>()
        var downloadedBeforeFile = 0L

        for ((index, spec) in specs.withIndex()) {
            if (!spec.url.startsWith("https://", ignoreCase = true)) {
                val msg = "Only HTTPS model downloads are allowed."
                _state.value = DownloadState(error = msg)
                return@withContext Result.failure(IllegalArgumentException(msg))
            }

            val dest = File(targetDir, spec.fileName)
            dest.parentFile?.mkdirs()
            val tmp = File(targetDir, "${spec.fileName}.part")
            tmp.parentFile?.mkdirs()
            if (tmp.exists()) tmp.delete()

            _state.value = DownloadState(
                activeId = packId,
                progress = downloadedBeforeFile.toFloat() / totalExpected.toFloat(),
                message = "Downloading ${spec.fileName} (${index + 1}/${specs.size})…"
            )

            var conn: HttpURLConnection? = null
            try {
                conn = JulyHttpClient.open(
                    url = spec.url,
                    method = "GET",
                    connectTimeoutMs = 15_000,
                    readTimeoutMs = 60_000,
                    doOutput = false
                )
                conn.instanceFollowRedirects = true
                val code = conn.responseCode
                if (code !in 200..299) {
                    val msg = "Download failed (HTTP $code) for ${spec.fileName}."
                    _state.value = DownloadState(error = msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                val fileTotal = conn.contentLengthLong.takeIf { it > 0 } ?: spec.expectedBytes
                val md = MessageDigest.getInstance("SHA-256")
                var fileRead = 0L
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        while (true) {
                            if (cancelRequested.get()) {
                                throw CancellationException("Download cancelled")
                            }
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            fileRead += n
                            val pct = ((downloadedBeforeFile + fileRead).toFloat() /
                                (downloadedBeforeFile + fileTotal).coerceAtLeast(1L).toFloat())
                                .coerceIn(0f, 1f)
                            _state.value = DownloadState(
                                activeId = packId,
                                progress = pct,
                                message = "Downloading ${spec.fileName}…"
                            )
                        }
                    }
                }
                val hex = md.digest().joinToString("") { "%02x".format(it) }
                if (!spec.sha256.isNullOrBlank() && !spec.sha256.equals(hex, ignoreCase = true)) {
                    tmp.delete()
                    val msg = "SHA-256 mismatch for ${spec.fileName}."
                    _state.value = DownloadState(error = msg)
                    return@withContext Result.failure(SecurityException(msg))
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                digests[spec.fileName] = hex
                downloadedBeforeFile += fileRead
            } catch (e: CancellationException) {
                tmp.delete()
                _state.value = DownloadState(message = "Download cancelled.")
                return@withContext Result.failure(e)
            } catch (e: Exception) {
                tmp.delete()
                val msg = "Download failed: ${e.message ?: e.javaClass.simpleName}"
                _state.value = DownloadState(error = msg)
                return@withContext Result.failure(e)
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

        _state.value = DownloadState(
            progress = 1f,
            message = "Downloaded successfully."
        )
        Result.success(digests)
    }

    private fun availableBytes(dir: File): Long = runCatching {
        val stat = StatFs(dir.absolutePath)
        stat.availableBytes
    }.getOrDefault(-1L)
}
