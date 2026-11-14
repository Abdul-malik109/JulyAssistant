package com.july.assistant

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class AssistantService : Service(), TextToSpeech.OnInitListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private val audioExec = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private lateinit var tts: TextToSpeech

    @Volatile private var running = true
    @Volatile private var capturing = false
    @Volatile private var isSpeaking = false
    @Volatile private var ignoreUntil = 0L

    private var timeoutJob: Job? = null
    private var isReady = false
    private var isAwake = false
    private var ttsReady = false
    private var openedThisCommand = false
    private var onSpeechDone: (() -> Unit)? = null
    private var pendingCalls: List<Pair<String, JSONObject>>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        tts = TextToSpeech(this, this)
        scope.launch(Dispatchers.IO) { loadModel() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start foreground", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        capturing = false
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        audioExec.shutdownNow()
        tts.stop()
        tts.shutdown()
        super.onDestroy()
    }

    // ---------- Notification ----------

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "July Assistant", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(status: String = "Say \"Hey July\". Tap Stop to turn me off."): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("July is listening")
            .setContentText(status)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    // debug builds only: shows live status in the notification
    private fun showStatus(text: String) {
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    // ---------- TTS ----------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts.language = Locale.US
        tts.setSpeechRate(0.8f)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { speechFinished() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { speechFinished() } }
        })
        ttsReady = true
    }

    private fun speechFinished() {
        ignoreUntil = SystemClock.elapsedRealtime() + 500   // ignore the tail of my own voice
        isSpeaking = false
        val cb = onSpeechDone
        onSpeechDone = null
        cb?.invoke()
    }

    private fun speak(text: String, then: (() -> Unit)? = null) {
        if (!ttsReady) { then?.invoke(); return }
        isSpeaking = true
        onSpeechDone = then
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "JulyTTS")
    }

    // ---------- Models ----------

    private fun loadModel() {
        try {
            if (!modelReady) {
                val needle = assets.open("needle3.cact").use { it.readBytes() }
                if (NeedleBridge.nativeLoad(needle) < 0) {
                    Log.e(TAG, "Needle load failed: ${NeedleBridge.nativeLastError()}"); return
                }
                val whistle = assets.open("whistle.cact").use { it.readBytes() }
                if (NeedleBridge.nativeLoad(whistle) < 0) {
                    Log.e(TAG, "Whistle load failed: ${NeedleBridge.nativeLastError()}"); return
                }
                if (NeedleBridge.nativeInit("", TOOLS) < 0) {
                    Log.e(TAG, "Init failed: ${NeedleBridge.nativeLastError()}"); return
                }
                modelReady = true
            }
            main.post {
                if (!running) return@post
                isReady = true
                startCapture()
                speak("July is ready.")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error loading models", e)
        }
    }

    private fun runNeedle(text: String): String {
        NeedleBridge.nativeReset()
        var r = NeedleBridge.nativeComplete(text.take(300), 128)
        val noCalls = r.startsWith("ERROR") || runCatching {
            JSONObject(r).optJSONArray("function_calls")?.length() ?: 0
        }.getOrDefault(0) == 0
        if (noCalls) {
            NeedleBridge.nativeInit("", TOOLS)
            r = NeedleBridge.nativeComplete(text.take(300), 128)
        }
        return r
    }

    // ---------- Microphone capture (own mic, no Google recognizer) ----------

    private fun startListeningLoop() {      // kept so the flow code below stays the same
        if (running && isReady) startCapture()
    }

    private fun startCapture() {
        if (capturing) return
        capturing = true
        Thread { captureLoop() }.start()
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, SAMPLE_RATE)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed", e)
            main.post { showStatus("AudioRecord failed: ${e.message}") }
            capturing = false; return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialized")
            main.post { showStatus("AudioRecord not initialized") }
            rec.release(); capturing = false; return
        }

        var agc: AutomaticGainControl? = null
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(rec.audioSessionId)
                agc?.enabled = true
            }
        } catch (_: Exception) {}

        val frame = ShortArray(FRAME)
        val preRoll = ArrayDeque<ShortArray>()
        var seg = ArrayList<ShortArray>()
        var inSpeech = false
        var loud = 0
        var quiet = 0
        var noise = 300.0
        var lastLog = 0L

        rec.startRecording()
        Log.d(TAG, "Mic capture started")
        while (capturing && running) {
            val n = rec.read(frame, 0, FRAME)
            if (n < 0) {
                Log.e(TAG, "mic read error $n")
                main.post { showStatus("mic read error $n") }
                break
            }
            if (n == 0) continue

            if (isSpeaking || SystemClock.elapsedRealtime() < ignoreUntil) {
                inSpeech = false; seg = ArrayList(); preRoll.clear(); loud = 0; quiet = 0
                continue
            }

            val copy = frame.copyOf(n)
            val level = rms(copy)

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastLog > 2000) {
                lastLog = nowMs
                val silenced = if (Build.VERSION.SDK_INT >= 29)
                    rec.activeRecordingConfiguration?.isClientSilenced else null
                val msg = "mic ${level.toInt()} noise ${noise.toInt()} silenced=$silenced"
                Log.d(TAG, msg)
                main.post { showStatus(msg) }
            }

            val threshold = maxOf(noise * 2.5, 350.0)

            if (!inSpeech) {
                preRoll.addLast(copy)
                if (preRoll.size > 15) preRoll.removeFirst()
                if (level > threshold) loud++ else {
                    loud = 0
                    noise = (noise * 0.95 + level * 0.05).coerceAtLeast(50.0)
                }
                if (loud >= 2) {
                    inSpeech = true
                    seg.addAll(preRoll)
                    preRoll.clear()
                    quiet = 0
                }
            } else {
                seg.add(copy)
                if (level > threshold * 0.6) quiet = 0 else quiet++
                if (quiet >= 40 || seg.size >= 600) {
                    if (seg.size - quiet >= 10) submit(seg)
                    seg = ArrayList()
                    inSpeech = false
                    loud = 0
                }
            }
        }
        try { rec.stop() } catch (_: Exception) {}
        rec.release()
        agc?.release()
        capturing = false
        Log.d(TAG, "Mic capture stopped")
    }

    private fun rms(a: ShortArray): Double {
        var s = 0.0
        for (v in a) s += v.toDouble() * v
        return sqrt(s / a.size)
    }

    private fun submit(frames: List<ShortArray>) {
        if (!busy.compareAndSet(false, true)) return
        var total = 0
        for (f in frames) total += f.size
        val pcm = FloatArray(total)
        var k = 0
        for (f in frames) for (v in f) pcm[k++] = v / 32768f

        try {
            audioExec.execute {
                val json = NeedleBridge.nativeTranscribe(pcm, pcm.size, KEYWORDS)
                if (json.startsWith("ERROR")) Log.e(TAG, json)
                val text = runCatching { JSONObject(json).optString("text") }
                    .getOrDefault("").lowercase(Locale.US).trim()
                main.post {
                    busy.set(false)
                    if (running && text.isNotEmpty()) {
                        d("Heard: $text")
                        showStatus("heard: $text")
                        handleVoiceInput(text)
                    } else if (running) {
                        showStatus("no speech recognised")
                    }
                }
            }
        } catch (e: Exception) {
            busy.set(false)
        }
    }

    // ---------- Conversation flow ----------

    private fun handleVoiceInput(text: String) {
        if (!isAwake) {
            val m = WAKE.find(text) ?: return
            isAwake = true
            startTimeoutTimer()
            val rest = text.substring(m.range.last + 1).trim(' ', ',', '.', '!', '?')
            if (rest.split(" ").size >= 2) processVoiceCommand(rest)   // "hey july open whatsapp"
            else speak("Yes?")
            return
        }

        timeoutJob?.cancel()
        val pending = pendingCalls
        if (pending != null) {
            pendingCalls = null
            when {
                isNo(text) -> { speak("Cancelled.") { afterCommand() }; return }
                isYes(text) -> { runCalls(pending); return }
            }
        }
        processVoiceCommand(text)
    }

    private fun processVoiceCommand(text: String) {
        scope.launch {
            val response = withContext(Dispatchers.IO) { runNeedle(text) }
            d("AI Response: $response")
            handleResponse(response)
        }
    }

    private fun handleResponse(json: String) {
        try {
            val root = JSONObject(json)
            val calls = parseCalls(root.optJSONArray("function_calls"))
                .sortedBy { if (it.first == "open_app") 0 else 1 }
            val confidence = root.optDouble("confidence", 0.0)

            val safe = calls.all { it.first == "open_app" || it.first == "click_text" }
            val runAt = if (safe) 0.3 else CONF_RUN
            val minAt = if (safe) 0.3 else CONF_MIN

            if (!root.optBoolean("success") || calls.isEmpty() || confidence < minAt) {
                speak("I am not sure what you meant.") { afterCommand() }
                return
            }
            if (confidence < runAt) {
                pendingCalls = calls
                speak("Did you mean ${describe(calls)}? Say yes or no.") { startTimeoutTimer() }
                return
            }
            runCalls(calls)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse response", e)
            afterCommand()
        }
    }

    private fun runCalls(calls: List<Pair<String, JSONObject>>) {
        scope.launch {
            for ((i, call) in calls.withIndex()) {
                executeAction(call.first, call.second)
                if (i < calls.size - 1) delay(3000)
            }
            afterCommand()
        }
    }

    private fun afterCommand() {
        openedThisCommand = false
        startTimeoutTimer()
    }

    private fun startTimeoutTimer() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(AWAKE_MS)
            isAwake = false          // silent: back to waiting for "Hey July"
            pendingCalls = null
        }
    }

    // ---------- Security: validate and sanitize ----------

    private fun parseCalls(arr: JSONArray?): List<Pair<String, JSONObject>> {
        val out = mutableListOf<Pair<String, JSONObject>>()
        if (arr == null) return out
        for (i in 0 until minOf(arr.length(), MAX_CALLS)) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.optString("name")
            val args = c.optJSONObject("arguments") ?: continue
            if (name in ALLOWED_TOOLS) out.add(name to args)
        }
        return out
    }

    private fun clean(s: String): String =
        s.filter { !it.isISOControl() }.trim().take(MAX_ARG_LEN)

    private fun describe(calls: List<Pair<String, JSONObject>>): String =
        calls.joinToString(" then ") { (name, args) ->
            when (name) {
                "open_app" -> "open ${clean(args.optString("app_name"))}"
                "click_text" -> "click ${clean(args.optString("text"))}"
                "type_text" -> "type ${clean(args.optString("text"))}"
                else -> name
            }
        }

    private fun words(t: String) = t.split(Regex("\\W+")).filter { it.isNotEmpty() }
    private fun isYes(t: String) = words(t).any { it in YES_WORDS }
    private fun isNo(t: String) = words(t).any { it in NO_WORDS }

    private fun d(msg: String) {
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) Log.d(TAG, msg)
    }

    // ---------- Actions ----------

    private fun executeAction(name: String, args: JSONObject) {
        when (name) {
            "open_app" -> {
                val appName = clean(args.optString("app_name")).lowercase()
                val pkg = ALLOWED_APPS[appName]
                if (pkg == null) {
                    executeAction("click_text", JSONObject().put("text", appName))
                    return
                }
                speak("Opening $appName")
                launchPackage(pkg)
                openedThisCommand = true
            }
            "click_text" -> {
                val target = clean(
                    args.optString("text").replace("contact", "", true).replace("chat", "", true)
                )
                if (target.isEmpty()) return
                val svc = JulyAccessibilityService.instance
                if (svc == null) { speak("Please turn on the accessibility service."); return }
                speak("Clicking $target")
                val delayMs = if (openedThisCommand) 4000L else 300L
                main.postDelayed({
                    svc.clickOnTextScrolling(target) { ok ->
                        if (!ok) speak("I couldn't find $target")
                    }
                }, delayMs)
            }
            "type_text" -> {
                val t = clean(args.optString("text"))
                if (t.isEmpty()) return
                val svc = JulyAccessibilityService.instance
                if (svc == null) { speak("Please turn on the accessibility service."); return }
                speak("Typing")
                svc.typeText(t)
            }
        }
    }

    private fun launchPackage(pkg: String) {
        packageManager.getLaunchIntentForPackage(pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
        }
    }

    companion object {
        private const val TAG = "NeedleTest"
        private const val CHANNEL_ID = "july_listening"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "com.july.assistant.STOP"

        private const val SAMPLE_RATE = 16000
        private const val FRAME = 320                // 20 ms
        private const val AWAKE_MS = 10_000L
        private const val CONF_RUN = 0.7
        private const val CONF_MIN = 0.4
        private const val MAX_CALLS = 4
        private const val MAX_ARG_LEN = 200

        @Volatile private var modelReady = false

        // helps Whistle recognise these words
        private const val KEYWORDS = "Hey July\nJuly\nWhatsApp\nYouTube\nChrome"

        private val WAKE = Regex("\\b(july|julie|julia|jully|joly)\\b")
        private val ALLOWED_TOOLS = setOf("open_app", "click_text", "type_text")
        private val ALLOWED_APPS = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "camera" to "com.sec.android.app.camera",
            "settings" to "com.android.settings"
        )
        private val YES_WORDS = setOf("yes", "yeah", "yep", "sure", "ok", "okay", "confirm")
        private val NO_WORDS = setOf("no", "nope", "cancel", "stop")

        private const val TOOLS = """[
            {"name":"open_app","description":"Launch one of these apps only: WhatsApp, YouTube, Chrome, Camera, Settings",
             "parameters":{"type":"object",
             "properties":{"app_name":{"type":"string","description":"App name"}},
             "required":["app_name"]}},
            {"name":"click_text","description":"Open a chat or tap a contact name, button or text on the screen",
             "parameters":{"type":"object",
             "properties":{"text":{"type":"string","description":"Contact name or button text"}},
             "required":["text"]}},
            {"name":"type_text","description":"Type text into the currently active text field",
             "parameters":{"type":"object",
             "properties":{"text":{"type":"string","description":"The text to type"}},
             "required":["text"]}}
        ]"""
    }
}