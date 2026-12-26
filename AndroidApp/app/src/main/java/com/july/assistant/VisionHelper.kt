package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Eyes for July: one lightweight camera frame or one accessibility screenshot,
 * answered by Gemini Flash.
 *
 * Frames leave the phone only for this explicit request. Camera frames are a
 * single JPEG capped at 640x480 and the camera is released immediately; no
 * preview surface or long-lived session is kept on a 4 GB phone.
 */
object VisionHelper {

    private const val TAG = "JulyVision"
    private const val GEMINI_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent"

    /** Chosen source, normalised. */
    enum class Source { SCREEN, CAMERA }

    fun parseSource(raw: String): Source =
        if (raw.trim().equals("camera", ignoreCase = true)) Source.CAMERA else Source.SCREEN

    sealed class Result {
        data class Ok(val text: String) : Result()
        data class Fail(val message: String) : Result()
    }

    private val screenChangeDetector = FrameChangeDetector()

    /** Captures the requested frame and asks Gemini. Never throws. */
    suspend fun describe(
        context: Context,
        source: Source,
        question: String
    ): Result = withContext(Dispatchers.IO) {
        if (Brain.keyFor("gemini").isEmpty()) {
            return@withContext Result.Fail("No Gemini key is saved, so I cannot see that, sir.")
        }
        if (source == Source.SCREEN) {
            val fg = JulyAccessibilityService.instance?.lastForegroundPackage
            if (ProtectedApps.isProtected(fg) || ActionPolicy.isSensitivePackage(fg)) {
                return@withContext Result.Fail("Screen capture is blocked on protected apps, sir.")
            }
        }
        val frame = when (source) {
            Source.SCREEN -> JulyAccessibilityService.instance?.takeScreenshotJpeg()
            Source.CAMERA -> runCatching { captureCameraJpeg(context) }.getOrNull()
        }
        if (frame == null || frame.isEmpty()) {
            return@withContext Result.Fail(
                if (source == Source.CAMERA) {
                    "The camera is unavailable or permission was denied, sir."
                } else {
                    "I cannot capture the screen right now, sir."
                }
            )
        }
        if (source == Source.SCREEN && !screenChangeDetector.hasChanged(frame)) {
            return@withContext Result.Fail("The screen hasn't changed since my last check, sir.")
        }
        askGemini(frame, question.ifBlank { "What is in this image?" })
    }

    // ---------------------------------------------------------------- Gemini REST

    private fun askGemini(jpeg: ByteArray, question: String): Result {
        val key = Brain.keyFor("gemini")
        val encoded = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "You are July, a calm, witty butler. Answer the user's question about " +
                                "the image in one or two short spoken sentences, addressing them as " +
                                "\"sir\". Never read private banking or password details aloud; if the " +
                                "image shows them, refuse briefly."
                        )
                    )
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "role", "user"
                    ).put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", question))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/jpeg")
                                        .put("data", encoded)
                                )
                            )
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.2).put("maxOutputTokens", 220)
            )

        var last = "I could not look at that, sir."
        for (model in Brain.geminiModels()) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(String.format(GEMINI_URL, model)).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 6000
                conn.readTimeout = 20000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.outputStream.use { it.write(body.toString().toByteArray()) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = runCatching { stream?.bufferedReader()?.readText() }
                    .getOrNull().orEmpty()
                if (code != 200) {
                    last = "HTTP $code · ${apiError(raw)}"
                    if (code == 400 || code == 404) continue
                    if (code == 401 || code == 403 || code == 429) break
                    continue
                }
                val text = parseText(raw)
                if (text.isNotBlank()) return Result.Ok(text)
                last = "Gemini returned no answer, sir."
            } catch (e: Exception) {
                Log.w(TAG, "Vision request failed", e)
                last = "I could not reach Gemini, sir."
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return Result.Fail(last)
    }

    private fun parseText(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val candidates = root.optJSONArray("candidates") ?: return ""
        for (i in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(i)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: continue
            val text = StringBuilder()
            for (j in 0 until parts.length()) {
                val t = parts.optJSONObject(j)?.optString("text").orEmpty()
                if (t.isNotBlank()) text.append(t)
            }
            if (text.isNotBlank()) return text.toString().trim()
        }
        return ""
    }

    private fun apiError(raw: String): String {
        val message = runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.optString("message")
                ?: root.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return message?.take(160) ?: "Gemini error"
    }

    // ---------------------------------------------------------------- camera

    /**
     * Opens the back camera, grabs one JPEG, and tears everything down. Blocks
     * the calling IO thread only; called from [describe] off the main thread.
     */
    private fun captureCameraJpeg(context: Context): ByteArray? {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return null
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            val facing = runCatching {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
            }.getOrNull()
            facing == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return null

        val size = runCatching {
            val map = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            val small = sizes.filter { it.width <= 640 && it.height <= 480 }
                .maxByOrNull { it.width * it.height }
            small ?: sizes.minByOrNull { it.width * it.height }
        }.getOrNull() ?: return null

        val thread = HandlerThread("july-camera")
        thread.start()
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
        val imageLatch = CountDownLatch(1)
        val bytes = AtomicReference<ByteArray?>()
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireNextImage() }.getOrNull()
            if (image != null) {
                try {
                    val buffer = image.planes[0].buffer
                    val out = ByteArrayOutputStream(buffer.remaining())
                    val chunk = ByteArray(16 * 1024)
                    while (buffer.hasRemaining()) {
                        val n = minOf(buffer.remaining(), chunk.size)
                        buffer.get(chunk, 0, n)
                        out.write(chunk, 0, n)
                    }
                    bytes.set(out.toByteArray())
                } catch (e: Exception) {
                    Log.w(TAG, "Camera frame read failed", e)
                } finally {
                    image.close()
                    imageLatch.countDown()
                }
            } else {
                imageLatch.countDown()
            }
        }, handler)

        val openLatch = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>()
        val sessionRef = AtomicReference<CameraCaptureSession?>()
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    deviceRef.set(camera)
                    openLatch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    openLatch.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "Camera error $error")
                    runCatching { camera.close() }
                    openLatch.countDown()
                }
            }, handler)
            if (!openLatch.await(3, TimeUnit.SECONDS)) return null
            val device = deviceRef.get() ?: return null

            val sessionLatch = CountDownLatch(1)
            device.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        sessionRef.set(session)
                        sessionLatch.countDown()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionLatch.countDown()
                    }
                },
                handler
            )
            if (!sessionLatch.await(3, TimeUnit.SECONDS)) return null
            val session = sessionRef.get() ?: return null

            val request = runCatching {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                }.build()
            }.getOrNull() ?: return null

            session.capture(request, null, handler)
            imageLatch.await(4, TimeUnit.SECONDS)
        } catch (e: SecurityException) {
            Log.w(TAG, "Camera permission missing", e)
        } catch (e: Exception) {
            Log.w(TAG, "Camera capture failed", e)
        } finally {
            runCatching { sessionRef.get()?.close() }
            runCatching { deviceRef.get()?.close() }
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
        }
        return bytes.get()
    }
}
