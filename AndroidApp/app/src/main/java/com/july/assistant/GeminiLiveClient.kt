package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Gemini Live over a dependency-free WebSocket.
 *
 * Mic 16 kHz PCM is streamed straight to Gemini; 24 kHz PCM replies are played
 * on an AudioTrack, so conversation latency is sub-second and barge-in is
 * instant. Function calls come back as native tool calls and are handed to
 * [Listener.onToolCall], which applies the same ActionPolicy checks as the
 * normal pipeline. Anything that goes wrong calls [Listener.onFallback] once.
 *
 * No OkHttp/Ktor dependency is added: this is a small WSS client, which keeps
 * the APK at its current size and RAM use low.
 */
class GeminiLiveClient(
    context: Context,
    private val apiKey: String,
    private val systemPrompt: String,
    private val listener: Listener
) {

    interface Listener {
        fun onReady()
        fun onAudioLevel(level: Float)
        fun onInterrupted()
        fun onTurnComplete()
        fun onToolCall(id: String, name: String, args: JSONObject, reply: (String) -> Unit)
        fun onFallback(reason: String)
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val fellBack = AtomicBoolean(false)

    @Volatile private var socket: SSLSocket? = null
    @Volatile private var output: OutputStream? = null
    private val outLock = Any()

    @Volatile private var mic: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    private val playback = LinkedBlockingQueue<ByteArray>()
    @Volatile private var audioLive = false
    @Volatile private var muteUntil = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({ connectAndRead() }, "july-live-ws").apply { isDaemon = true }.start()
        Thread({ playbackLoop() }, "july-live-out").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        stopMic()
        audioLive = false
        playback.clear()
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
        runCatching { output?.close() }
        output = null
        runCatching { socket?.close() }
        socket = null
    }

    /** Local barge-in: stop the current reply immediately. */
    fun interrupt() {
        playback.clear()
        muteUntil = android.os.SystemClock.elapsedRealtime() + 1_500
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        audioLive = false
    }

    // ---------------------------------------------------------------- connect

    private fun connectAndRead() {
        try {
            val uri = URI(Brain.LIVE_WS_ENDPOINT)
            val host = uri.host ?: throw IllegalStateException("No Live host")
            val port = if (uri.port > 0) uri.port else 443
            val path = (uri.rawPath ?: "/") +
                "?key=" + URLEncoder.encode(apiKey, "UTF-8")
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(host, port) as SSLSocket
            socket = ssl
            ssl.soTimeout = 0
            ssl.startHandshake()

            val key = ByteArray(16).also { random.nextBytes(it) }
            val keyB64 = Base64.encodeToString(key, Base64.NO_WRAP)
            val request = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(keyB64).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("x-goog-api-key: ").append(apiKey).append("\r\n")
                append("\r\n")
            }
            val out = ssl.outputStream
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()
            output = out

            val input = BufferedInputStream(ssl.inputStream)
            if (!readHandshake(input)) {
                fallback("Live handshake refused")
                return
            }
            sendJson(setupMessage())
            readFrames(input)
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Live connection failed (${e.javaClass.simpleName})")
                fallback("Live connection failed")
            }
        } finally {
            if (running.get()) fallback("Live connection closed")
        }
    }

    private fun readHandshake(input: InputStream): Boolean {
        val header = ByteArrayOutputStream()
        var last4 = 0
        while (header.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return false
            header.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        val text = header.toString("US-ASCII")
        return text.startsWith("HTTP/1.1 101") || text.startsWith("HTTP/1.0 101")
    }

    private fun setupMessage(): String {
        val declarations = JSONArray()
        ToolRegistry.ALL.forEach { spec ->
            declarations.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("parameters", spec.parameters)
            )
        }
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", "Kore")
                    )
                )
            )
        // Extended thinking is opt-in: newer Live models accept a dynamic
        // thinking budget, older ones reject it, and the caller falls back.
        if (Brain.liveThinking()) {
            generationConfig.put(
                "thinkingConfig",
                JSONObject().put("thinkingBudget", -1)
            )
        }
        return JSONObject()
            .put(
                "setup",
                JSONObject()
                    .put("model", "models/${Brain.liveModel()}")
                    .put("generationConfig", generationConfig)
                    .put(
                        "systemInstruction",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", systemPrompt))
                        )
                    )
                    .put(
                        "tools",
                        JSONArray().put(JSONObject().put("functionDeclarations", declarations))
                    )
            )
            .toString()
    }

    // ---------------------------------------------------------------- frames

    private fun readFrames(input: InputStream) {
        val fragment = ByteArrayOutputStream()
        var fragmentOpcode = -1
        while (running.get()) {
            val b0 = input.read()
            if (b0 < 0) return
            val b1 = input.read()
            if (b1 < 0) return
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                length = ((input.read() shl 8) or input.read()).toLong()
            } else if (length == 127L) {
                var v = 0L
                repeat(8) { v = (v shl 8) or input.read().toLong() }
                length = v
            }
            if (length > MAX_FRAME) {
                throw IllegalStateException("Live frame too large")
            }
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }

            when (opcode) {
                0x8 -> return
                0x9 -> sendFrame(0xA, payload)
                0xA -> Unit
                0x1, 0x2 -> {
                    fragment.reset()
                    fragmentOpcode = opcode
                    fragment.write(payload)
                    if (fin) dispatch(fragmentOpcode, fragment.toByteArray())
                }
                0x0 -> {
                    fragment.write(payload)
                    if (fin) dispatch(fragmentOpcode, fragment.toByteArray())
                }
            }
        }
    }

    private fun dispatch(opcode: Int, payload: ByteArray) {
        if (payload.isEmpty()) return
        val text = String(payload, Charsets.UTF_8)
        if (opcode == 0x1 || text.trimStart().startsWith("{")) handleEvent(text)
    }

    private fun sendJson(json: String) {
        sendFrame(0x1, json.toByteArray(Charsets.UTF_8))
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        try {
            synchronized(outLock) {
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                val len = payload.size
                when {
                    len < 126 -> header.write(0x80 or len)
                    len <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write((len shr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        var v = len.toLong()
                        val bytes = ByteArray(8)
                        for (i in 7 downTo 0) {
                            bytes[i] = (v and 0xFF).toByte()
                            v = v shr 8
                        }
                        header.write(bytes)
                    }
                }
                val mask = ByteArray(4).also { random.nextBytes(it) }
                header.write(mask)
                out.write(header.toByteArray())
                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
                out.write(masked)
                out.flush()
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Live send failed (${e.javaClass.simpleName})")
                fallback("Live send failed")
            }
        }
    }

    // ---------------------------------------------------------------- events

    private fun handleEvent(text: String) {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (root.has("setupComplete")) {
            main.post {
                listener.onReady()
                startMic()
            }
            return
        }
        root.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("interrupted", false)) {
                interrupt()
                muteUntil = 0L
                main.post { listener.onInterrupted() }
            }
            val turn = content.optJSONObject("modelTurn")
            val parts = turn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                    val data = inline?.optString("data").orEmpty()
                    if (data.isNotEmpty()) playPcm(data)
                }
            }
            if (content.optBoolean("turnComplete", false)) {
                main.post { listener.onTurnComplete() }
            }
        }
        val calls = root.optJSONObject("toolCall")?.optJSONArray("functionCalls")
        if (calls != null) {
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id")
                val name = call.optString("name")
                val args = call.optJSONObject("args") ?: JSONObject()
                if (name.isBlank()) continue
                main.post {
                    listener.onToolCall(id, name, args) { result ->
                        sendToolResponse(id, name, result)
                    }
                }
            }
        }
    }

    private fun sendToolResponse(id: String, name: String, result: String) {
        val response = JSONObject()
            .put(
                "toolResponse",
                JSONObject().put(
                    "functionResponses",
                    JSONArray().put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put(
                                "response",
                                JSONObject().put("result", result.take(600))
                            )
                    )
                )
            )
        sendJson(response.toString())
    }

    // ---------------------------------------------------------------- microphone

    private fun startMic() {
        if (!running.get()) return
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            fallback("Microphone permission missing")
            return
        }
        if (mic != null) return
        val min = AudioRecord.getMinBufferSize(
            MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(min, MIC_RATE / 5 * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord failed", e)
            fallback("Microphone unavailable")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            fallback("Microphone unavailable")
            return
        }
        mic = record
        record.startRecording()
        Thread({ micLoop(record) }, "july-live-mic").apply { isDaemon = true }.start()
    }

    private fun micLoop(record: AudioRecord) {
        val samples = ShortArray(MIC_RATE / 20) // 50 ms
        val pcm = ByteArray(samples.size * 2)
        while (running.get() && mic === record) {
            val n = try {
                record.read(samples, 0, samples.size)
            } catch (e: Exception) {
                -1
            }
            if (n <= 0) continue
            var sum = 0.0
            val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val s = samples[i]
                buffer.putShort(s)
                sum += (s.toDouble() * s)
            }
            val level = (Math.sqrt(sum / n) / 7000.0).coerceIn(0.0, 1.0).toFloat()
            main.post { listener.onAudioLevel(level) }
            val len = n * 2
            val bytes = if (len == pcm.size) pcm else pcm.copyOf(len)
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val message = JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "mediaChunks",
                    JSONArray().put(
                        JSONObject()
                            .put("mimeType", "audio/pcm;rate=$MIC_RATE")
                            .put("data", encoded)
                    )
                )
            )
            sendJson(message.toString())
        }
    }

    private fun stopMic() {
        val record = mic
        mic = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
    }

    // ---------------------------------------------------------------- playback

    private fun playPcm(base64: String) {
        if (android.os.SystemClock.elapsedRealtime() < muteUntil) return
        val bytes = runCatching { Base64.decode(base64, Base64.NO_WRAP) }.getOrNull() ?: return
        if (bytes.isEmpty()) return
        audioLive = true
        playback.offer(bytes)
    }

    private fun playbackLoop() {
        while (running.get() || playback.isNotEmpty()) {
            val chunk = try {
                playback.poll(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                return
            } ?: continue
            val audio = ensureTrack() ?: continue
            try {
                if (!audioLive) {
                    runCatching { audio.pause() }
                    runCatching { audio.flush() }
                    audioLive = true
                }
                audio.write(chunk, 0, chunk.size)
            } catch (e: Exception) {
                Log.w(TAG, "Live playback failed", e)
            }
        }
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        val min = AudioTrack.getMinBufferSize(
            OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min, OUT_RATE / 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack failed", e)
            return null
        }
        created.play()
        track = created
        return created
    }

    // ---------------------------------------------------------------- helpers

    private fun fallback(reason: String) {
        if (!fellBack.compareAndSet(false, true)) return
        running.set(false)
        stopMic()
        playback.clear()
        main.post { listener.onFallback(reason) }
        runCatching { socket?.close() }
    }

    private fun InputStream.readFully(target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val n = read(target, offset, target.size - offset)
            if (n < 0) throw IllegalStateException("Live stream ended")
            offset += n
        }
    }

    private companion object {
        const val TAG = "JulyLive"
        const val MIC_RATE = 16_000
        const val OUT_RATE = 24_000
        const val MAX_FRAME = 2 * 1024 * 1024
    }
}
