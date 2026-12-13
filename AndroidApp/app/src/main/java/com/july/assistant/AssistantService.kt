package com.july.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings as AndroidSettings
import android.provider.Telephony
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.telephony.SmsManager
import android.telecom.TelecomManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sqrt

class AssistantService : Service(), TextToSpeech.OnInitListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private val audioExec = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private lateinit var tts: TextToSpeech

    @Volatile private var running = true
    @Volatile private var shuttingDown = false
    @Volatile private var shutdownFinished = false
    @Volatile private var capturing = false
    @Volatile private var isSpeaking = false
    @Volatile private var ignoreUntil = 0L
    @Volatile private var pttActive = false
    @Volatile private var pttBypassUntil = 0L

    private var isReady = false
    private var isAwake = false
    private var ttsReady = false
    private var openedThisCommand = false
    @Volatile private var commandAbortedByUser = false
    private var lastOpenedPkg: String? = null
    private var lastContactName: String? = null
    private var lastExecutedTool: String? = null
    private var lastExecutedTarget: String? = null
    private var lastExecutedAt = 0L
    private var onSpeechDone: (() -> Unit)? = null

    private var pendingAction: PendingAction? = null
    private var pendingContact: PendingContact? = null
    private var pendingPlaylist: PendingPlaylist? = null
    private var diag: DiagnosticLogger.CommandContext? = null

    private val UI_TREE_TOOLS = setOf(
        "open_app", "click_text", "type_text", "open_url", "fill_form", "submit_form",
        "search_in_app", "youtube_search", "web_search", "open_search_result",
        "switch_google_account", "drive_search_and_share", "share_local_file",
        "wifi_control", "hotspot_control", "brightness_control", "audio_control",
        "open_qr_scanner", "quick_tile_control", "control_voice_recorder",
        "download_image", "dismiss_timer", "delete_alarm", "set_alarm", "set_timer",
        "play_music", "create_calendar_event", "navigate_to", "look_at_screen_or_camera",
        "pick_best_on_screen", "read_screen", "read_form", "send_whatsapp_message",
        "send_message", "send_sms", "call_contact"
    )
    private var confirmationJob: Job? = null
    private var awakeJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null

    /** Gemini Live session, when enabled and connected. */
    @Volatile private var live: GeminiLiveClient? = null
    @Volatile private var liveReady = false
    @Volatile private var liveBlocked = false

    /** Remaining "open WhatsApp → click Krishna → send" steps. */
    private val queuedSteps = ArrayDeque<String>()

    private var systemAsr: SpeechRecognizer? = null
    private var systemAsrFailures = 0
    @Volatile private var systemAsrRunning = false
    private var lastSettings: Settings? = null
    private var preferredEngine: String? = null
    private var fellBackToSystemTts = false
    private var activeLocale: Locale? = null

    private val localHistory = ArrayDeque<String>()
    private var lastCommand: String? = null
    private var torchOn = false

    /** Two-tier Quick Settings and hardware control. */
    private val quickSettings by lazy { QuickSettingsController(this) }

    /** Winning item from the last Jev pick, for "open it" follow-ups. */
    private var lastPickedOption: String? = null

    // Echo rejection while media plays on the speaker.
    private var echoCanceler: AcousticEchoCanceler? = null

    // Voice Recorder handoff.
    @Volatile private var isPausedForExternalRecorder = false
    private var recorderPackage: String? = null
    private var recorderWatchJob: Job? = null
    private var recorderCallback: AudioManager.AudioRecordingCallback? = null
    private var recorderStartedAt = 0L
    private var recorderForegroundSeen = false

    // Multi-turn form filling. Values stay local; only field labels are spoken.
    private var formSession: FormSession? = null
    private var pendingFormField: FormField? = null
    private var pendingFormProfileAsk = false
    private var pendingDriveChoice: PendingDriveChoice? = null

    /** True while an ask_user question is waiting for the user's next words. */
    private var awaitingDetail = false

    private data class PendingAction(
        val calls: List<Pair<String, JSONObject>>,
        val description: String
    )

    private data class PendingContact(
        val matches: List<ContactsHelper.Match>,
        val message: String,
        val channel: String = "whatsapp"
    )

    private data class PendingDriveChoice(
        val label: String,
        val whatsappContact: String
    )

    private data class PendingPlaylist(
        val candidates: List<String>,
        val appLabel: String,
        val pkg: String
    )

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        AuditLog.init(this)
        MyPeople.init(this)
        ApiKeys.init(this)
        Profiles.init(this)
        ProtectedApps.load(this)
        createChannel()
        preferredEngine = if (isPackageInstalled("com.google.android.tts")) {
            "com.google.android.tts"
        } else {
            null
        }
        tts = preferredEngine?.let { TextToSpeech(this, this, it) } ?: TextToSpeech(this, this)
        Log.d(TAG, "TTS engine requested: ${preferredEngine ?: "system default"}")
        AssistantState.serviceRunning.value = true
        AssistantState.running.value = true
        JulyWidgetProvider.refresh(this)
        AssistantState.modelsReady.value = modelReady
        scope.launch(Dispatchers.IO) { loadModel() }
        scope.launch {
            var seenStop = AssistantState.stopRequested.value
            AssistantState.stopRequested.collect { value ->
                if (value != seenStop) {
                    seenStop = value
                    if (running) stopSelf()
                }
            }
        }
        scope.launch {
            AppSettings.state.collect { settings ->
                val previous = lastSettings
                lastSettings = settings
                // Only re-pick the English voice when that setting actually
                // changed; otherwise a Tamil selection would be reset to English
                // on every unrelated settings update.
                if (ttsReady && (previous == null || previous.naturalVoice != settings.naturalVoice)) {
                    applyVoice(settings.naturalVoice)
                }
                if (previous != null && isReady &&
                    (previous.useSystemSpeech != settings.useSystemSpeech ||
                        previous.groqWhisperStt != settings.groqWhisperStt ||
                        previous.speechLanguage != settings.speechLanguage)
                ) {
                    restartCapture()
                }
                if (previous != null && isReady &&
                    previous.liveVoice != settings.liveVoice
                ) {
                    liveBlocked = false
                    stopLive()
                    startListeningSource()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_INTERRUPT -> {
                interruptSpeech()
                return START_NOT_STICKY
            }
            ACTION_PTT_DOWN -> {
                beginPushToTalk()
                return START_NOT_STICKY
            }
            ACTION_PTT_UP -> {
                endPushToTalk()
                return START_NOT_STICKY
            }
            ACTION_CONFIRM -> {
                handleNotificationDecision(true)
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> {
                handleNotificationDecision(false)
                return START_NOT_STICKY
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(
                    NOTIF_ID,
                    buildNotification(AssistantState.status.value),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, buildNotification(AssistantState.status.value))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start foreground", e)
            AssistantState.error.value = "Android refused the microphone foreground service."
            stopSelf()
        }
        if (intent?.action == ACTION_TEST_VOICE) {
            val lang = intent.getStringExtra(EXTRA_VOICE_LANG) ?: "en"
            main.postDelayed({ cycleAndSpeakVoice(lang) }, 300)
        }
        if (intent?.action == ACTION_TEST_LOCAL_VOICE) {
            val lang = intent.getStringExtra(EXTRA_VOICE_LANG) ?: "en"
            val sample = if (lang == "ta") {
                "வணக்கம் சார். நான் ஜூலை. இது என் குரல்."
            } else {
                "Very well, sir. This is the on-device voice."
            }
            main.postDelayed({ testLocalVoice(sample, lang == "ta") }, 300)
        }
        return START_NOT_STICKY
    }

    /**
     * Lets the notification buttons answer a pending question, so a silent
     * confirmation can never cause an action the user did not see.
     */
    private fun handleNotificationDecision(confirm: Boolean) {
        val pending = pendingAction
        if (pending == null) {
            updateStatus(defaultIdleStatus())
            return
        }
        clearPending()
        if (confirm) {
            AuditLog.add("confirm", "yes (notification)")
            runCalls(pending.calls)
        } else {
            AuditLog.add("confirm", "no (notification)")
            speak("Very well, sir.", force = true) { afterCommand() }
        }
    }

    override fun onDestroy() {
        running = false
        capturing = false
        systemAsrRunning = false
        stopLive()
        AssistantState.hearing.value = false
        AssistantState.audioLevel.value = 0f
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        pendingAction = null
        pendingContact = null
        pendingFormField = null
        pendingFormProfileAsk = false
        pendingDriveChoice = null
        formSession = null
        queuedSteps.clear()
        Brain.reset()
        VoiceOutput.stop()
        confirmationJob?.cancel()
        awakeJob?.cancel()
        abandonAudioFocus()
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        audioExec.shutdownNow()
        if (::tts.isInitialized) {
            tts.stop()
            tts.shutdown()
        }
        AssistantState.serviceRunning.value = false
        AssistantState.running.value = false
        JulyWidgetProvider.refresh(this)
        AssistantState.modelsReady.value = modelReady
        AssistantState.status.value = "Stopped"
        AssistantState.activity.value = "idle"
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "July Assistant", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(status: String): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("July Assistant")
            .setContentText(status.take(90))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)

        if (pendingAction != null) {
            val yes = PendingIntent.getService(
                this, 1,
                Intent(this, AssistantService::class.java).setAction(ACTION_CONFIRM),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val no = PendingIntent.getService(
                this, 2,
                Intent(this, AssistantService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "Yes", yes).addAction(0, "No", no)
        }

        return builder.addAction(0, "Stop", stop).build()
    }

    private fun updateStatus(text: String) {
        AssistantState.status.value = text
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(text))
        }
    }

    /** Publishes the pill state; the accessibility service renders it. */
    private fun setActivity(value: String) {
        AssistantState.activity.value = value
    }

    // ------------------------------------------------------------------ speech output

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            if (!fellBackToSystemTts && preferredEngine != null) {
                fellBackToSystemTts = true
                Log.w(TAG, "Preferred TTS engine failed; using the system default")
                runCatching { tts.shutdown() }
                tts = TextToSpeech(this, this)
                return
            }
            Log.e(TAG, "TTS init failed")
            return
        }
        ttsReady = true
        // Voice lists are often empty for a few hundred ms after binding.
        main.postDelayed({ applyVoice(AppSettings.state.value.naturalVoice) }, 500)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { speechFinished() } }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { speechFinished() } }
        })
        // Warm the engine so the first real sentence does not crawl while the
        // synthesiser is still starting up.
        runCatching { tts.speak(" ", TextToSpeech.QUEUE_FLUSH, null, "JulyWarmup") }
    }

    /**
     * Picks the most natural available female English (India) voice.
     * Network voices sound markedly more human; when the user turns
     * "Natural voice" off we stay on the offline voices instead.
     */
    private fun applyVoice(preferNetwork: Boolean, attempt: Int = 0) {
        if (!ttsReady) return
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        if (voices.isEmpty() && attempt < 10) {
            main.postDelayed({ applyVoice(preferNetwork, attempt + 1) }, 400)
            return
        }
        applyVoiceFor(Locale.forLanguageTag("en-IN"), preferNetwork)
    }

    /**
     * Switches the TTS language for one utterance. English replies use the
     * Indian English voice; Tamil replies use a Tamil voice when the engine
     * has one installed. A voice picked with "Next voice" in the UI wins.
     */
    private fun applyVoiceFor(
        locale: Locale,
        preferNetwork: Boolean,
        forceName: String? = null,
        attempt: Int = 0
    ) {
        if (!ttsReady) return
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        if (voices.isEmpty() && attempt < 8) {
            // The engine can publish its voice list a few hundred ms late.
            main.postDelayed({ applyVoiceFor(locale, preferNetwork, forceName, attempt + 1) }, 350)
            return
        }
        val available = runCatching { tts.isLanguageAvailable(locale) >= 0 }.getOrDefault(false)
        // Some engines return a negative availability code but still expose the
        // language's voices, so always set the language and inspect the list.
        runCatching { tts.language = locale }

        val sameLanguage = voices.filter { it.locale.language == locale.language }
        val exact = sameLanguage.filter {
            it.locale.country.equals(locale.country, ignoreCase = true)
        }
        val pool = exact.ifEmpty { sameLanguage }
        val settings = AppSettings.state.value
        val saved = if (locale.language == "ta") {
            settings.voiceNameTamil
        } else {
            settings.voiceNameEnglish
        }
        val chosen = forceName?.let { name -> pool.firstOrNull { it.name == name } }
            ?: saved.takeIf { it.isNotBlank() }?.let { name -> pool.firstOrNull { it.name == name } }
            ?: pool.maxByOrNull { voiceScore(it, preferNetwork) }

        if (chosen == null) {
            activeLocale = locale
            if (locale.language == "ta") {
                AssistantState.ttsWarning.value =
                    "No Tamil voice is installed. In Speech Services by Google, install Tamil voice data."
            }
            Log.w(TAG, "No TTS voice for $locale (available=$available, voices=${voices.size})")
            return
        }

        runCatching { tts.voice = chosen }
        activeLocale = chosen.locale
        val female = isFemaleVoice(chosen)
        // If the engine only has an unmarked or male Tamil voice, lift the pitch
        // slightly so the reply is still feminine rather than a man's voice.
        tts.setPitch(if (locale.language == "ta" && !female) 1.12f else 1.0f)
        // Butler pace: slightly brisk and smooth, never hurried.
        tts.setSpeechRate(0.94f)
        AssistantState.ttsVoice.value = chosen.name
        if (locale.language == "ta") {
            AssistantState.ttsWarning.value = when {
                !available ->
                    "Tamil voice data may be missing. Install Tamil in Speech Services by Google."
                !female ->
                    "No clearly female Tamil voice was found; using ${chosen.name} with a softer pitch."
                else -> null
            }
        } else {
            AssistantState.ttsWarning.value = null
        }
        Log.d(
            TAG,
            "TTS engine=${preferredEngine ?: "default"} voices=${voices.size} " +
                "available=$available chosen=${chosen.name}/${chosen.locale} female=$female"
        )
    }

    private fun containsTamil(text: String): Boolean =
        text.any { it.code in 0x0B80..0x0BFF }


    /** "Next voice" in the UI: saves the next installed voice and speaks a sample. */
    private fun cycleAndSpeakVoice(lang: String, attempt: Int = 0) {
        val tamil = lang == "ta"
        val locale = Locale.forLanguageTag(if (tamil) "ta-IN" else "en-IN")
        if (!ttsReady) {
            if (attempt < 8) {
                main.postDelayed({ cycleAndSpeakVoice(lang, attempt + 1) }, 500)
                return
            }
            AssistantState.ttsWarning.value = "The voice engine is still starting. Try again in a moment."
            return
        }
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        val sameLanguage = voices.filter { it.locale.language == locale.language }
        val exact = sameLanguage.filter { it.locale.country.equals(locale.country, true) }
        val pool = exact.ifEmpty { sameLanguage }.sortedBy { it.name }
        if (pool.isEmpty()) {
            AssistantState.ttsWarning.value = if (tamil) {
                "No Tamil voice is installed. Install Tamil voice data in Speech Services by Google."
            } else {
                "No English (India) voice is installed."
            }
            speak("No ${if (tamil) "Tamil" else "English"} voice is installed, sir.", force = true)
            return
        }
        val settings = AppSettings.state.value
        val current = if (tamil) settings.voiceNameTamil else settings.voiceNameEnglish
        val currentIndex = pool.indexOfFirst { it.name == current }
        val next = pool[(currentIndex + 1).mod(pool.size)]
        AppSettings.update {
            if (tamil) it.copy(voiceNameTamil = next.name) else it.copy(voiceNameEnglish = next.name)
        }
        applyVoiceFor(locale, settings.naturalVoice, forceName = next.name)

        val sample = if (tamil) {
            "வணக்கம் சார். நான் ஜூலை. இது தமிழ் குரல்."
        } else {
            "Very well, sir. This is the English voice."
        }
        AuditLog.add("july", sample)
        requestAudioFocus()
        isSpeaking = true
        onSpeechDone = null
        tts.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "JulyVoiceTest")
    }

    private fun isFemaleVoice(voice: Voice): Boolean {
        val name = voice.name.lowercase(Locale.US)
        if (name.contains("female") || name.contains("woman")) return true
        if (FEMALE_VOICE_HINTS.any { name.contains(it) }) return true
        return FEMALE_SUFFIX.containsMatchIn(name)
    }

    private fun isMaleVoice(voice: Voice): Boolean {
        if (isFemaleVoice(voice)) return false
        val name = voice.name.lowercase(Locale.US)
        if (name.contains("male")) return true
        if (MALE_VOICE_HINTS.any { name.contains(it) }) return true
        return MALE_SUFFIX.containsMatchIn(name)
    }

    private fun voiceScore(voice: Voice, preferNetwork: Boolean): Int {
        var score = 0
        when (voice.locale.country.uppercase(Locale.US)) {
            "IN" -> score += 60
            "US" -> score += 20
            "GB", "AU" -> score += 15
            else -> score += 5
        }
        if (voice.quality >= Voice.QUALITY_HIGH) score += 12
        if (voice.isNetworkConnectionRequired == preferNetwork) score += 8
        else if (voice.isNetworkConnectionRequired) score += 2
        // Female voices are the whole point of this assistant; prefer them even
        // over a slightly nicer quality tier.
        if (isFemaleVoice(voice)) score += 18
        else if (isMaleVoice(voice)) score -= 16
        val name = voice.name.lowercase(Locale.US)
        if (name.contains("low")) score -= 6
        return score
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun speechFinished() {
        ignoreUntil = SystemClock.elapsedRealtime() + 500
        isSpeaking = false
        abandonAudioFocus()
        setActivity(
            when {
                pendingAction != null || pendingContact != null -> "confirm"
                isReady && running -> "listening"
                else -> "idle"
            }
        )
        val cb = onSpeechDone
        onSpeechDone = null
        cb?.invoke()
    }

    private fun speak(text: String, force: Boolean = false, then: (() -> Unit)? = null) {
        DiagnosticLogger.spoken(diag, text)
        // Live mode speaks with Gemini's own 24 kHz audio; any local TTS would
        // talk over it. Keep the audit trail and callbacks, skip the voice.
        if (live != null && !shuttingDown) {
            if (text.isNotBlank()) {
                AuditLog.add("july", text)
                updateStatus(text.take(80))
            }
            then?.invoke()
            return
        }
        if (text.isNotBlank()) {
            updateStatus(text.take(80))
        }
        if (!force && !AppSettings.state.value.speakReplies) {
            then?.invoke()
            return
        }
        AuditLog.add("july", text)
        val settings = AppSettings.state.value
        val tamil = containsTamil(text)
        // Match the reply language: Tamil in, Tamil out; otherwise Indian English.
        val target = if (tamil) "ta" else "en"
        // The selected TTS engine is preferred; the phone's female voice is the
        // safety net when a model, runtime, key or file is missing.
        val useVoiceEngine = VoiceOutput.canSpeak(this, tamil)
        if (!ttsReady && !useVoiceEngine) {
            then?.invoke()
            return
        }
        val natural = settings.naturalVoice
        if (activeLocale?.language != target) {
            when (target) {
                "ta" -> applyVoiceFor(Locale.forLanguageTag("ta-IN"), natural)
                else -> applyVoice(natural)
            }
        }
        val spoken = if (settings.briefReplies) shorten(text) else text

        if (useVoiceEngine) {
            requestAudioFocus()
            isSpeaking = true
            setActivity("speaking")
            onSpeechDone = then
            val started = VoiceOutput.speak(
                this,
                spoken,
                tamil,
                onDone = { main.post { speechFinished() } },
                onFailure = { main.post { speakLocally(spoken) } }
            )
            if (started) return
            isSpeaking = false
            onSpeechDone = null
        }

        requestAudioFocus()
        speakLocally(spoken)
    }

    /** The Android engine path, also used when local synthesis fails. */
    private fun speakLocally(spoken: String) {
        if (!ttsReady) {
            val cb = onSpeechDone
            onSpeechDone = null
            isSpeaking = false
            setActivity(if (isReady) "listening" else "idle")
            cb?.invoke()
            return
        }
        VoiceOutput.stop()
        isSpeaking = true
        setActivity("speaking")
        tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "JulyTTS")
    }

    /** Speaks a sample with only the offline VITS model, for the Settings test. */
    private fun testLocalVoice(sample: String, tamil: Boolean) {
        if (!VoiceOutput.ready(this, tamil)) {
            AssistantState.ttsWarning.value = VoiceOutput.status(this)
            speak(sample, force = true)
            return
        }
        requestAudioFocus()
        isSpeaking = true
        setActivity("speaking")
        onSpeechDone = { setActivity(if (isReady) "listening" else "idle") }
        val started = VoiceOutput.speak(
            this,
            sample,
            tamil,
            onDone = { main.post { speechFinished() } },
            onFailure = { main.post { speakLocally(sample) } }
        )
        if (!started) speakLocally(sample)
    }

    /** Keeps a long answer to the first sentence or two (Jarvis is brief). */
    private fun shorten(text: String, limit: Int = 220): String {
        if (text.length <= limit) return text
        val cut = text.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), limit)
        return if (cut > 40) text.substring(0, cut + 1).trim() else text.take(limit).trim() + "…"
    }

    /** Pause music/podcasts briefly while July talks, then let go. */
    private fun requestAudioFocus() {
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .build()
            focusRequest = request
            am.requestAudioFocus(request)
        }.onFailure { Log.w(TAG, "Audio focus request failed", it) }
    }

    private fun abandonAudioFocus() {
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        }
    }

    // ------------------------------------------------------------------ models

    private fun loadModel() {
        try {
            if (!modelReady) {
                updateStatus("Loading July's on-device brain…")
                val needle = assets.open("needle3.cact").use { it.readBytes() }
                if (NeedleBridge.nativeLoad(needle) < 0) {
                    fail("Needle load failed: ${NeedleBridge.nativeLastError()}")
                    return
                }
                val whistle = assets.open("whistle.cact").use { it.readBytes() }
                if (NeedleBridge.nativeLoad(whistle) < 0) {
                    fail("Whistle load failed: ${NeedleBridge.nativeLastError()}")
                    return
                }
                var rc = NeedleBridge.nativeInit("", ToolRegistry.needleJson())
                if (rc < 0) {
                    Log.w(TAG, "Full tool set did not fit, falling back to core tools")
                    rc = NeedleBridge.nativeInit("", ToolRegistry.needleJson(onlyCore = true))
                }
                if (rc < 0) {
                    fail("Init failed: ${NeedleBridge.nativeLastError()}")
                    return
                }
                modelReady = true
            }
            main.post {
                if (!running) return@post
                isReady = true
                isAwake = !AppSettings.state.value.wakeWordRequired
                AssistantState.modelsReady.value = true
                AssistantState.error.value = null
                updateStatus(defaultIdleStatus())
                startListeningSource()
                speak("At your service, sir.")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error loading models", e)
            fail("Model error: ${e.message}")
        }
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        AssistantState.error.value = message
        main.post {
            updateStatus("Model error")
            speak("My on-device model failed to load.")
        }
    }

    private fun defaultIdleStatus(): String =
        if (AppSettings.state.value.wakeWordRequired) {
            "Waiting for \"${AppSettings.state.value.customWakePhrase.ifBlank { "hey july" }}\""
        } else {
            "Listening"
        }

    // ------------------------------------------------------------------ microphone

    /**
     * Speech input priority: Groq Whisper (when a key exists and we are online),
     * then the phone's recogniser, then the bundled Whistle model.
     *
     * Whisper uses the same 16 kHz PCM capture as Whistle, so both share the
     * microphone path; only the transcription step differs.
     */
    private fun startListeningSource() {
        if (shouldUseLive()) {
            startLive()
            return
        }
        if (GroqStt.ready(this)) {
            Log.d(TAG, "Speech input: Groq whisper-large-v3-turbo")
            setActivity("listening")
            startCapture()
            return
        }
        val useSystem = AppSettings.state.value.useSystemSpeech
        val available = SpeechRecognizer.isRecognitionAvailable(this)
        Log.d(
            TAG,
            "Speech input: system=$useSystem available=$available " +
                "language=${AppSettings.state.value.speechLanguage} " +
                "groq=${GroqStt.status(this)}"
        )
        if (useSystem && available) {
            setActivity("listening")
            startSystemListening()
        } else {
            if (useSystem) {
                AssistantState.error.value =
                    "Phone speech service not found; using July's offline model."
            }
            setActivity("listening")
            startCapture()
        }
    }

    private fun startSystemListening() {
        if (systemAsrRunning) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            startCapture()
            return
        }
        systemAsrRunning = true
        systemAsrFailures = 0
        main.post { beginSystemListen() }
    }

    private fun beginSystemListen() {
        if (!systemAsrRunning || !running) return
        if (isSpeaking || SystemClock.elapsedRealtime() < ignoreUntil) {
            main.postDelayed({ beginSystemListen() }, 250)
            return
        }
        if (micPaused()) {
            main.postDelayed({ beginSystemListen() }, 1000)
            return
        }
        runCatching {
            if (systemAsr == null) {
                systemAsr = createBestRecognizer()
            }
            systemAsr?.startListening(buildRecognizerIntent())
        }.onFailure {
            Log.e(TAG, "System speech recogniser failed to start", it)
            fallbackToOfflineSpeech()
        }
    }

    /**
     * Press-and-hold on the pill. It deliberately bypasses the "not while
     * speaking" and speaker-echo gates: holding the pill is an explicit
     * instruction to listen right now.
     */
    private fun beginPushToTalk() {
        if (!running || shuttingDown) return
        pttActive = true
        pttBypassUntil = SystemClock.elapsedRealtime() + 15_000
        isAwake = true
        if (AppSettings.state.value.wakeWordRequired) scheduleSleep()
        isSpeaking = false
        ignoreUntil = 0L
        runCatching { tts.stop() }
        runCatching { live?.interrupt() }
        abandonAudioFocus()
        setActivity("listening")
        updateStatus("Listening (hold)…")
        if (shouldUseLive()) {
            startLive()
            return
        }
        val systemReady = AppSettings.state.value.useSystemSpeech &&
            SpeechRecognizer.isRecognitionAvailable(this)
        if (systemReady) {
            systemAsrRunning = true
            systemAsrFailures = 0
            main.post {
                runCatching {
                    if (systemAsr == null) systemAsr = createBestRecognizer()
                    systemAsr?.cancel()
                    systemAsr?.startListening(buildRecognizerIntent())
                }.onFailure {
                    Log.e(TAG, "Push-to-talk recogniser failed", it)
                    fallbackToOfflineSpeech()
                }
            }
        } else if (!capturing) {
            startCapture()
        }
    }

    /** Release of the pill: finalise the current utterance. */
    private fun endPushToTalk() {
        if (!pttActive) return
        pttActive = false
        // Keep the echo gate open briefly so the result of this utterance is
        // accepted even while music is playing on the loudspeaker.
        pttBypassUntil = SystemClock.elapsedRealtime() + 3_000
        if (systemAsrRunning) {
            main.post { runCatching { systemAsr?.stopListening() } }
        }
    }

    private fun isPushToTalkBypass(): Boolean =
        pttActive || SystemClock.elapsedRealtime() < pttBypassUntil

    /**
     * Google's recognition service understands Tamil far more reliably than
     * some OEM defaults (Samsung's, for example, often rejects `ta-IN`). Prefer
     * it when it is installed, with a safe fallback to the phone default.
     */
    private fun createBestRecognizer(): SpeechRecognizer? {
        val component = findGoogleRecognizer()
        val recognizer = runCatching {
            if (component != null) {
                SpeechRecognizer.createSpeechRecognizer(this, component)
            } else {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
        }.getOrElse {
            Log.w(TAG, "Preferred recogniser failed; using the default", it)
            SpeechRecognizer.createSpeechRecognizer(this)
        }
        recognizer.setRecognitionListener(systemListener)
        Log.d(TAG, "Recogniser service=${component?.flattenToShortString() ?: "phone default"}")
        return recognizer
    }

    /** Finds Google's recogniser even if the component name differs by build. */
    private fun findGoogleRecognizer(): ComponentName? {
        val known = ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
        )
        if (runCatching { packageManager.getServiceInfo(known, 0) }.isSuccess) return known
        val services = runCatching {
            packageManager.queryIntentServices(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0
            )
        }.getOrDefault(emptyList())
        return services.asSequence()
            .mapNotNull { it.serviceInfo }
            .firstOrNull { it.packageName.contains("google", ignoreCase = true) }
            ?.let { ComponentName(it.packageName, it.name) }
    }

    /**
     * "Listen only while the screen is on" saves a lot of battery: the mic is
     * released while the phone is in a pocket. It is off by default.
     */
    private fun micPaused(): Boolean {
        if (isPausedForExternalRecorder) return true
        if (!AppSettings.state.value.listenOnlyScreenOn) return false
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return !pm.isInteractive
    }

    /** Music playing through the loudspeaker, not headphones or Bluetooth. */
    private fun speakerMusicActive(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (!am.isMusicActive) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val privateRoutes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        val external = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in privateRoutes }
        }.getOrDefault(false)
        return !external
    }

    /**
     * While a video or song plays through the speaker, only an explicit media,
     * volume or stop command (or the wake phrase) may be treated as speech.
     */
    private fun isPlaybackCommand(text: String): Boolean {
        val lower = text.lowercase(Locale.US)
        if (wakePattern().containsMatchIn(lower)) return true
        return PLAYBACK_COMMAND.containsMatchIn(lower)
    }

    private fun buildRecognizerIntent(): Intent {
        val language = AppSettings.state.value.speechLanguage
        val primary = if (language == "auto") "en-IN" else language
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, primary)
            // Some services honour the preference but ignore EXTRA_LANGUAGE.
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, primary)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
            .apply {
                if (language == "auto" && Build.VERSION.SDK_INT >= 33) {
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
                    putExtra("android.speech.extra.LANGUAGE_SWITCH_ALLOWED", true)
                }
            }
    }

    private val systemListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!isSpeaking) updateStatus("Listening…")
        }

        override fun onBeginningOfSpeech() {
            AssistantState.hearing.value = true
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            AssistantState.hearing.value = false
        }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            AssistantState.hearing.value = false
            if (!systemAsrRunning) return
            // During push-to-talk a cancel/restart can surface as ERROR_CLIENT.
            // Never switch the recogniser off because of it; just listen again.
            if (pttActive || SystemClock.elapsedRealtime() < pttBypassUntil) {
                main.postDelayed({ beginSystemListen() }, 250)
                return
            }
            Log.w(TAG, "Speech error $error (language=${AppSettings.state.value.speechLanguage})")
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                SpeechRecognizer.ERROR_CLIENT -> {
                    fallbackToOfflineSpeech()
                    return
                }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    // Do not count this as a generic failure: falling back to the
                    // bundled English-only model would make Tamil impossible.
                    AssistantState.error.value =
                        "This phone's speech service does not support the selected language. " +
                            "Install Speech Services by Google and its Tamil language data."
                    main.postDelayed({ beginSystemListen() }, 1500)
                    return
                }
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> {
                    AssistantState.error.value =
                        "Speech recognition needs internet or the offline language pack."
                    main.postDelayed({ beginSystemListen() }, 1500)
                    return
                }
            }
            systemAsrFailures++
            if (systemAsrFailures >= 8) {
                fallbackToOfflineSpeech()
                return
            }
            main.postDelayed({ beginSystemListen() }, 350)
        }

        override fun onResults(results: Bundle?) {
            AssistantState.hearing.value = false
            systemAsrFailures = 0
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                ?.lowercase(Locale.US)
                .orEmpty()
            if (text.isNotEmpty() &&
                !isSpeaking &&
                SystemClock.elapsedRealtime() >= ignoreUntil
            ) {
                handleVoiceInput(text, "android-speech")
            }
            main.postDelayed({ beginSystemListen() }, 350)
        }
    }

    /** Android's speech service is missing or refused: go back to the APK model. */
    private fun fallbackToOfflineSpeech() {
        Log.w(TAG, "Falling back to the bundled offline speech model")
        systemAsrRunning = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        AssistantState.error.value =
            "Phone speech service is unavailable. Using July's offline speech model."
        AppSettings.update { it.copy(useSystemSpeech = false) }
        main.postDelayed({
            if (running && isReady && !capturing) startCapture()
        }, 500)
    }

    private fun restartCapture() {
        systemAsrRunning = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        capturing = false
        stopLive()
        main.postDelayed({
            if (!running || !isReady) return@postDelayed
            startListeningSource()
        }, 700)
    }

    // ------------------------------------------------------------------ live voice

    private var liveGeneration = 0

    private fun shouldUseLive(): Boolean =
        running && !shuttingDown && !liveBlocked &&
            AppSettings.state.value.liveVoice &&
            Brain.keyFor("gemini").isNotEmpty()

    /**
     * Starts Gemini Live and hands it the microphone. Any local capture or
     * recogniser is stopped first so two sessions never fight over the mic.
     */
    private fun startLive() {
        if (live != null) return
        capturing = false
        systemAsrRunning = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        AssistantState.hearing.value = false
        val gen = ++liveGeneration
        val client = GeminiLiveClient(
            this,
            Brain.keyFor("gemini"),
            BrainPrompts.system(),
            object : GeminiLiveClient.Listener {
                override fun onReady() {
                    if (gen != liveGeneration) return
                    liveReady = true
                    setActivity("listening")
                    updateStatus("Live voice · listening")
                }

                override fun onAudioLevel(level: Float) {
                    if (gen != liveGeneration) return
                    AssistantState.audioLevel.value = level
                }

                override fun onInterrupted() {
                    if (gen != liveGeneration) return
                    setActivity("listening")
                }

                override fun onTurnComplete() {
                    if (gen != liveGeneration) return
                    if (liveReady) {
                        setActivity("listening")
                        updateStatus(defaultIdleStatus())
                        scheduleSleep()
                    }
                }

                override fun onToolCall(
                    id: String,
                    name: String,
                    args: JSONObject,
                    reply: (String) -> Unit
                ) {
                    if (gen != liveGeneration) return
                    handleLiveToolCall(name, args, reply)
                }

                override fun onFallback(reason: String) {
                    main.post {
                        if (gen == liveGeneration) handleLiveFallback(reason)
                    }
                }
            }
        )
        live = client
        liveReady = false
        requestAudioFocus()
        setActivity("listening")
        updateStatus("Connecting live voice…")
        // Give the failing local capture loop a moment to release the mic.
        main.postDelayed({
            if (live === client && running && !shuttingDown) client.start()
        }, 350)
    }

    private fun stopLive() {
        liveGeneration++
        liveReady = false
        val client = live
        live = null
        client?.stop()
        AssistantState.audioLevel.value = 0f
        AssistantState.hearing.value = false
        abandonAudioFocus()
    }

    private fun handleLiveFallback(reason: String) {
        if (shuttingDown) return
        Log.w(TAG, "Live voice fell back: $reason")
        liveBlocked = true
        stopLive()
        AssistantState.error.value =
            "Live voice is unavailable. Using the standard voice."
        if (running && isReady) {
            main.postDelayed({
                if (running && isReady && live == null) startListeningSource()
            }, 400)
        }
    }

    /**
     * Runs a Live tool call through the same policy as typed commands.
     * Only AUTO tools run directly; CONFIRM/BLOCK calls are answered to the
     * model so it can ask the user instead of bypassing the policy.
     */
    private fun handleLiveToolCall(
        name: String,
        args: JSONObject,
        reply: (String) -> Unit
    ) {
        scope.launch {
            if (!ToolRegistry.exists(name)) {
                reply("Unknown action.")
                return@launch
            }
            val call = name to args
            val decision = evaluate(call)
            when (decision.risk) {
                Risk.BLOCK -> {
                    AuditLog.add("blocked", "$name: ${decision.reason}")
                    AssistantState.lastAction.value = "Blocked $name"
                    reply("Refused. ${decision.reason}")
                    return@launch
                }
                Risk.CONFIRM -> {
                    reply(
                        "This needs the user's explicit confirmation. Ask them briefly " +
                            "and wait for a yes; do not assume it."
                    )
                    return@launch
                }
                Risk.AUTO -> Unit
            }
            if (AppSettings.state.value.dryRun) {
                reply("Dry run only. Nothing was changed.")
                return@launch
            }
            setActivity("thinking")
            val ok = executeAction(name, args)
            reply(
                if (ok) "Done: ${describe(listOf(call))}"
                else "Failed: ${describe(listOf(call))}"
            )
            if (liveReady) {
                setActivity("listening")
                updateStatus(defaultIdleStatus())
            }
        }
    }

    private fun startCapture() {
        if (capturing) return
        capturing = true
        Thread {
            var failures = 0
            while (capturing && running) {
                val clean = runCaptureSession()
                if (!running || !capturing) break
                if (clean) {
                    failures = 0
                } else {
                    failures++
                    if (failures >= MAX_CAPTURE_RETRIES) {
                        Log.e(TAG, "Microphone failed $failures times, giving up")
                        main.post {
                            AssistantState.error.value =
                                "The microphone stopped working. Tap Start listening to retry."
                            updateStatus("Microphone stopped")
                        }
                        break
                    }
                }
                // Back off so a broken audio device does not spin the CPU.
                Thread.sleep(minOf(5_000L, 500L * failures))
            }
            capturing = false
            Log.d(TAG, "Mic capture stopped")
        }.start()
    }

    /**
     * One microphone session. Returns true when it ended because July is
     * stopping, false when the audio device failed and a retry makes sense.
     */
    @SuppressLint("MissingPermission")
    private fun runCaptureSession(): Boolean {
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
            main.post {
                AssistantState.error.value = "Microphone failed: ${e.message}"
                updateStatus("Microphone failed")
            }
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialized")
            runCatching { rec.release() }
            main.post {
                AssistantState.error.value = "Microphone is not available."
                updateStatus("Microphone unavailable")
            }
            return false
        }

        var agc: AutomaticGainControl? = null
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(rec.audioSessionId)
                agc?.enabled = true
            }
        } catch (_: Exception) {
        }

        // Hardware echo cancellation keeps July from hearing its own speech and,
        // when a video plays on the speaker, from transcribing the video's
        // dialogue as a command.
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)
                echoCanceler?.enabled = true
            }
        } catch (_: Exception) {
            echoCanceler = null
        }

        val frame = ShortArray(FRAME)
        val preRoll = ArrayDeque<ShortArray>()
        var seg = ArrayList<ShortArray>()
        var inSpeech = false
        var loud = 0
        var quiet = 0
        var noise = 300.0
        var failed = false

        rec.startRecording()
        Log.d(TAG, "Mic capture started")
        while (capturing && running) {
            val n = rec.read(frame, 0, FRAME)
            if (n < 0) {
                Log.e(TAG, "mic read error $n")
                main.post { updateStatus("Reconnecting microphone…") }
                failed = true
                break
            }
            if (n == 0) continue

            if (micPaused()) {
                inSpeech = false
                seg = ArrayList()
                preRoll.clear()
                loud = 0
                quiet = 0
                Thread.sleep(400)
                continue
            }

            if (isSpeaking || SystemClock.elapsedRealtime() < ignoreUntil) {
                inSpeech = false
                AssistantState.hearing.value = false
                AssistantState.audioLevel.value = 0f
                seg = ArrayList()
                preRoll.clear()
                loud = 0
                quiet = 0
                continue
            }

            val copy = frame.copyOf(n)
            val level = rms(copy)
            AssistantState.audioLevel.value =
                (level / 7000.0).coerceIn(0.0, 1.0).toFloat()
            val mediaOnSpeaker = speakerMusicActive()
            val threshold = if (mediaOnSpeaker) {
                maxOf(noise * 6.0, 1300.0)
            } else {
                maxOf(noise * 2.5, 350.0)
            }

            if (!inSpeech) {
                preRoll.addLast(copy)
                if (preRoll.size > 15) preRoll.removeFirst()
                if (level > threshold) {
                    loud++
                } else {
                    loud = 0
                    noise = (noise * 0.95 + level * 0.05).coerceAtLeast(50.0)
                }
                if (loud >= 2) {
                    inSpeech = true
                    AssistantState.hearing.value = true
                    seg.addAll(preRoll)
                    preRoll.clear()
                    quiet = 0
                }
            } else {
                seg.add(copy)
                if (level > threshold * 0.6) quiet = 0 else quiet++
                // 45 frames ≈ 0.9 s of silence: long enough that a mid-sentence
                // pause ("…and send Krishna…") does not cut the command in half.
                if (quiet >= 45 || seg.size >= 1200) {
                    if (seg.size - quiet >= 10) submit(seg)
                    seg = ArrayList()
                    inSpeech = false
                    AssistantState.hearing.value = false
                    loud = 0
                }
            }
        }
        try { rec.stop() } catch (_: Exception) {}
        runCatching { rec.release() }
        agc?.release()
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        if (failed) main.post { updateStatus("Reconnecting microphone…") }
        return !failed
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
        val pcm = ShortArray(total)
        var k = 0
        for (f in frames) for (v in f) pcm[k++] = v

        audioExec.execute {
            // Groq first; on any failure the bundled Whistle model finishes the
            // same utterance completely offline.
            val groq = if (GroqStt.ready(this)) {
                GroqStt.transcribe(this, pcm, SAMPLE_RATE)
            } else {
                null
            }
            val text = if (!groq.isNullOrBlank()) groq else transcribeOffline(pcm)
            val engine = if (!groq.isNullOrBlank()) "groq-whisper" else "offline-whistle"
            main.post {
                busy.set(false)
                if (running && text.isNotEmpty()) {
                    handleVoiceInput(text, engine)
                } else if (running) {
                    updateStatus(defaultIdleStatus())
                    setActivity(if (isReady) "listening" else "idle")
                }
            }
        }
    }

    /** The bundled Whistle model, on floats normalised to [-1, 1]. */
    private fun transcribeOffline(pcm: ShortArray): String {
        val floats = FloatArray(pcm.size) { pcm[it] / 32768f }
        val json = NeedleBridge.nativeTranscribe(floats, floats.size, KEYWORDS)
        if (json.startsWith("ERROR")) Log.e(TAG, json)
        return runCatching { JSONObject(json).optString("text") }
            .getOrDefault("").lowercase(Locale.US).trim()
    }

    // ------------------------------------------------------------------ conversation

    /** Audio route snapshot for the INPUT record (no user audio is stored). */
    private fun audioDiagnostics(): Map<String, Any?> {
        val am = getSystemService(AudioManager::class.java)
        val musicActive = am?.isMusicActive == true
        val outputs = runCatching {
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val headsetTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET
        )
        val headset = outputs.any { it.type in headsetTypes }
        val speaker = outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        return mapOf(
            "isMusicActive" to musicActive,
            "headset" to headset,
            "speaker" to speaker,
            "output" to if (headset) "headset/bt" else if (speaker) "speaker" else "unknown"
        )
    }

    private fun handleVoiceInput(text: String, sttEngine: String = "unknown") {
        if (!running) return
        val svcForeground = JulyAccessibilityService.instance?.currentPackage()
        diag = DiagnosticLogger.beginCommand(
            commandText = text,
            sttEngine = sttEngine,
            foregroundPackage = svcForeground,
            audio = audioDiagnostics()
        )
        // Closing July must work immediately and must never be swallowed by the
        // wake gate or the speaker/echo filter, even while a timer or music is
        // playing. This is deliberately the first decision in the pipeline.
        if (LocalCommands.isShutdown(text)) {
            DiagnosticLogger.outcome(diag, "SUCCESS", "July stopped.")
            shutdownAssistant()
            return
        }
        val settings = AppSettings.state.value

        AssistantState.lastHeard.value = text
        AuditLog.add("heard", text)
        Log.d(TAG, "Heard: $text")
        // Fresh speech replaces any half-finished multi-step command.
        queuedSteps.clear()
        lastContactName = null

        // An open "which contact?" question comes before everything else.
        if (pendingContact != null) {
            handleContactChoice(text)
            return
        }
        // "Which playlist?" — the next sentence is the choice.
        if (pendingPlaylist != null) {
            handlePlaylistChoice(text)
            return
        }

        // A form question ("what should I put for Company?") must consume the
        // next sentence before it is mistaken for a new command.
        if (pendingFormField != null) {
            handleFormAnswer(text)
            return
        }
        if (pendingFormProfileAsk) {
            handleFormProfileChoice(text)
            return
        }
        val driveChoice = pendingDriveChoice
        if (driveChoice != null) {
            handleDriveVisibilityChoice(driveChoice, text)
            return
        }

        // Pending yes/no confirmation comes before the global "stop" command,
        // so "stop" while July is asking a question means "no".
        val pending = pendingAction
        if (pending != null) {
            when {
                isNo(text) -> {
                    clearPending()
                    speak("Very well, sir.") { afterCommand() }
                    return
                }
                isYes(text) -> {
                    clearPending()
                    runCalls(pending.calls)
                    return
                }
                else -> {
                    // The user said something else, so treat it as a new command.
                    clearPending()
                    AuditLog.add("confirm", "changed mind")
                }
            }
        }

        // "stop", "be quiet" and "cancel" silence July but keep it listening.
        if (LocalCommands.isInterrupt(text)) {
            interruptSpeech()
            return
        }

        // A video or song on the loudspeaker is not the user. Ignore anything
        // that is not the wake phrase or an explicit playback/volume command.
        if (speakerMusicActive() && !isPlaybackCommand(text) && !isPushToTalkBypass()) {
            AuditLog.add("ignored", "speaker playback")
            updateStatus(defaultIdleStatus())
            return
        }

        // Wake-word gate.
        if (settings.wakeWordRequired && !isAwake && !isPushToTalkBypass()) {
            val wake = wakePattern().find(text)
            if (wake != null) {
                isAwake = true
                scheduleSleep()
                val rest = text.substring(wake.range.last + 1).trim(' ', ',', '.', '!', '?')
                if (rest.split(Regex("\\s+")).count { it.isNotBlank() } >= 2) {
                    processVoiceCommand(rest)
                } else {
                    speak("Yes, sir?")
                }
                return
            }
            if (COMMAND_START.containsMatchIn(text)) {
                isAwake = true
                scheduleSleep()
                processVoiceCommand(text)
                return
            }
            AuditLog.add("ignored", "waiting for the wake word")
            updateStatus(defaultIdleStatus())
            return
        }

        if (settings.wakeWordRequired) scheduleSleep() else isAwake = true
        var command = stripWake(text)
        if (command.isBlank()) {
            speak("Yes, sir?")
            return
        }
        // "do that again" replays the last command without storing itself.
        if (REPEAT_COMMAND.containsMatchIn(command)) {
            val previous = lastCommand
            if (previous != null) {
                AuditLog.add("repeat", previous)
                command = previous
            }
        } else {
            lastCommand = command
        }
        val steps = CommandSplitter.split(command)
        queuedSteps.clear()
        queuedSteps.addAll(steps)
        runNextStep()
    }

    private fun runNextStep() {
        val next = queuedSteps.pollFirst() ?: return
        processVoiceCommand(next)
    }

    private fun processVoiceCommand(text: String) {
        updateStatus("Thinking…")
        setActivity("thinking")
        DeviceContext.refresh(this)
        // The last-action hint is only useful for the next minute.
        if (lastExecutedAt > 0L && System.currentTimeMillis() - lastExecutedAt > 60_000L) {
            BrainState.lastActionHint.value = ""
            lastExecutedTool = null
            lastExecutedTarget = null
        }
        // Local models often miss a bare "turn it off"; resolve it from the
        // action July just completed without needing the cloud.
        bareFollowUpCall(text)?.let { call ->
            BrainState.lastProvider.value = "Local follow-up"
            BrainState.lastModelId.value = "no model"
            AuditLog.add("ai", "follow-up: " + call.take(200))
            val quick = runCatching { JSONObject(call) }.getOrNull()
            val first = quick?.optJSONArray("function_calls")?.optJSONObject(0)
            DiagnosticLogger.routeLocal(
                diag,
                first?.optString("name").orEmpty(),
                first?.optJSONObject("arguments")
            )
            handleResponse(call)
            return
        }
        // Alarms and timers have a fixed grammar; do the clock arithmetic here
        // instead of trusting a model with it.
        LocalCommands.parse(text)?.let { quick ->
            BrainState.lastProvider.value = "Local command"
            BrainState.lastModelId.value = "no model"
            AuditLog.add("ai", "local: ${quick.toString().take(200)}")
            val call = quick.optJSONArray("function_calls")?.optJSONObject(0)
            DiagnosticLogger.routeLocal(
                diag,
                call?.optString("name").orEmpty(),
                call?.optJSONObject("arguments")
            )
            handleResponse(quick.toString())
            return
        }
        scope.launch {
            // Fast Jev intent router: only after local grammar declined and only
            // when a key is configured. A decisive category with extractable
            // arguments skips the slower Brain call; everything else falls
            // through untouched, so behaviour is unchanged without Jev.
            if (AppSettings.state.value.jevEnabled && JevClient.configured()) {
                val routed = withContext(Dispatchers.IO) { JevIntentRouter.route(text) }
                val focused = routed?.let { JevIntentRouter.focusedCall(it, text) }
                if (focused != null) {
                    BrainState.lastProvider.value = "Jev router"
                    BrainState.lastModelId.value = "$routed · ${JevClient.VERSION}"
                    AuditLog.add("ai", "jev route: $routed")
                    val payload = JSONObject().put(
                        "function_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("name", focused.first)
                                .put("arguments", focused.second)
                        )
                    )
                    DiagnosticLogger.routeLocal(diag, focused.first, focused.second)
                    handleResponse(payload.toString())
                    return@launch
                }
            }
            val reply = withContext(Dispatchers.IO) {
                if (AppSettings.state.value.cloudEnabled && Brain.hasProvider()) {
                    Brain.complete(text)
                } else {
                    null
                }
            }
            if (reply != null) {
                AuditLog.add("ai", "[${reply.provider}] " + reply.calls.joinToString { it.first })
                DiagnosticLogger.routeBrain(
                    diag,
                    reply.provider,
                    reply.model,
                    reply.calls.joinToString(",") { it.first },
                    reply.calls.firstOrNull()?.second
                )
                handleBrainReply(reply)
                return@launch
            }
            // No key, cloud off, or every provider refused: use the on-device
            // model, which understands simple English commands.
            if (AppSettings.state.value.cloudEnabled && Brain.hasProvider()) {
                AssistantState.error.value =
                    "Cloud providers are busy or out of free quota; using the on-device brain."
            }
            val json = withContext(Dispatchers.IO) { localNeedle(text) }
            // The on-device brain is now the active one, so "which model?" is
            // answered honestly even after a cloud failure.
            BrainState.lastProvider.value = "On-device Needle"
            BrainState.lastModelId.value = "needle3.cact"
            AuditLog.add("ai", json.take(240))
            val quick = runCatching { JSONObject(json) }.getOrNull()
            val first = quick?.optJSONArray("function_calls")?.optJSONObject(0)
            DiagnosticLogger.routeOnDevice(
                diag,
                first?.optString("name").orEmpty(),
                first?.optJSONObject("arguments")
            )
            handleResponse(json)
        }
    }

    /**
     * Turns a bare "turn it off"/"turn on" follow-up into the same tool call the
     * previous command used, as long as that command finished within a minute.
     */
    private fun bareFollowUpCall(text: String): String? {
        if (lastExecutedTool == null) return null
        if (System.currentTimeMillis() - lastExecutedAt > 60_000L) return null
        val t = text.lowercase(Locale.US)
            .replace(Regex("[.!?,]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val tool = lastExecutedTool ?: return null

        // "open it" / "pick that one" right after a Jev visual recommendation.
        if (tool == "pick_best_on_screen" && lastPickedOption != null &&
            Regex("^\\s*(open|select|choose|go with|that one|the best one)\\b").containsMatchIn(t)
        ) {
            val picked = lastPickedOption!!.replace(Regex("\\s*\\([^)]*\\)"), "").trim()
            if (picked.isNotEmpty()) {
                val args = JSONObject().put("text", picked)
                val calls = JSONArray().put(
                    JSONObject().put("name", "click_text").put("arguments", args)
                )
                return JSONObject()
                    .put("type", "call")
                    .put("success", true)
                    .put("function_calls", calls)
                    .put("confidence", 0.99)
                    .toString()
            }
        }

        val match = BARE_FOLLOW_UP.find(t) ?: return null
        val state = match.groupValues[1].lowercase(Locale.US)
        val action = if (state == "on") "on" else "off"
        val target = lastExecutedTarget.orEmpty()
        if (tool != "system_control" || target.isBlank()) return null
        val args = JSONObject().put("target", target).put("action", action)
        val calls = JSONArray().put(
            JSONObject().put("name", tool).put("arguments", args)
        )
        return JSONObject()
            .put("type", "call")
            .put("success", true)
            .put("function_calls", calls)
            .put("confidence", 0.99)
            .toString()
    }

    /** Remembers the completed action so the next prompt can resolve "it". */
    private fun rememberExecuted(name: String, args: JSONObject) {
        lastExecutedTool = name
        lastExecutedAt = System.currentTimeMillis()
        lastExecutedTarget = when (name) {
            "system_control", "media_control" -> clean(args.optString("target"))
                .ifBlank { clean(args.optString("action")) }
            "open_app" -> clean(args.optString("app_name"))
            "search_in_app" -> clean(args.optString("app_name"))
            else -> clean(args.optString("text")).ifBlank { name }
        }
        BrainState.lastActionHint.value = when (name) {
            "system_control" -> {
                val target = clean(args.optString("target"))
                val action = clean(args.optString("action")).lowercase(Locale.US)
                when {
                    target.isBlank() -> ""
                    action == "on" -> "$target turned on"
                    action == "off" -> "$target turned off"
                    action == "toggle" -> "$target toggled"
                    action.isBlank() || action == "open" -> "$target settings opened"
                    else -> "$target $action"
                }
            }
            "open_app" -> "opened ${clean(args.optString("app_name"))}"
            "search_in_app" ->
                "searched ${clean(args.optString("query"))} in ${clean(args.optString("app_name"))}"
            "clear_recent_apps" -> "recent apps cleared"
            "get_device_status" -> "read the device status"
            "open_search_result" -> "opened search result ${args.optInt("index", 1)}"
            else -> describe(listOf(name to args))
        }
    }

    /** Silences the current reply but keeps July awake and listening. */
    private fun interruptSpeech() {
        if (liveReady || live != null) {
            live?.interrupt()
            setActivity(if (liveReady) "listening" else "idle")
            if (liveReady) updateStatus(defaultIdleStatus())
            return
        }
        VoiceOutput.stop()
        if (ttsReady) runCatching { tts.stop() }
        isSpeaking = false
        onSpeechDone = null
        abandonAudioFocus()
        clearPending()
        clearPendingContact()
        clearPendingDriveChoice()
        pendingFormField = null
        pendingFormProfileAsk = false
        formSession = null
        setActivity(if (isReady) "listening" else "idle")
        if (isReady) updateStatus(defaultIdleStatus())
    }

    /**
     * "stop July" / "turn off July" / "go to sleep": speaks once, waits for TTS,
     * releases the mic and audio focus, hides the pill and stops the service.
     */
    private fun shutdownAssistant() {
        if (!running || shuttingDown) return
        shuttingDown = true
        running = false
        AssistantState.running.value = false
        capturing = false
        systemAsrRunning = false
        AssistantState.hearing.value = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        clearPending()
        clearPendingContact()
        clearPendingDriveChoice()
        pendingFormField = null
        pendingFormProfileAsk = false
        formSession = null
        queuedSteps.clear()
        setActivity("idle")
        AssistantState.status.value = "Stopped"
        // Cancel whatever July was saying, then give the goodbye a hard
        // 2.5-second ceiling so a stuck TTS engine can never block shutdown.
        runCatching { VoiceOutput.stop() }
        if (ttsReady) runCatching { tts.stop() }
        if (isReady) {
            speak("Shutting down, sir.", force = true) { finishShutdown() }
            main.postDelayed({ finishShutdown() }, 2_500L)
        } else {
            finishShutdown()
        }
    }

    private fun finishShutdown() {
        if (shutdownFinished) return
        shutdownFinished = true
        main.removeCallbacksAndMessages(null)
        capturing = false
        systemAsrRunning = false
        AssistantState.hearing.value = false
        AssistantState.running.value = false
        VoiceOutput.stop()
        if (ttsReady) runCatching { tts.stop() }
        abandonAudioFocus()
        recorderWatchJob?.cancel()
        recorderWatchJob = null
        unregisterRecorderCallback()
        JulyAccessibilityService.onForegroundPackage = null
        isPausedForExternalRecorder = false
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        setActivity("idle")
        AssistantState.serviceRunning.value = false
        AssistantState.modelsReady.value = false
        AssistantState.status.value = "Stopped"
        JulyWidgetProvider.refresh(this)
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    /** Turns a provider reply into the same JSON shape the action layer expects. */
    private fun handleBrainReply(reply: BrainReply) {
        if (reply.calls.isEmpty()) {
            val answer = clean(reply.text)
            if (answer.isNotEmpty()) {
                AuditLog.add("answer", answer)
                speak(answer) { afterCommand() }
            } else {
                speak("I'm afraid I didn't understand that, sir.") { afterCommand() }
            }
            return
        }
        val ask = reply.calls.firstOrNull { it.first == "ask_user" }
        if (ask != null) {
            val question = clean(ask.second.optString("question"))
                .ifBlank { "Could you tell me a little more, sir?" }
            AuditLog.add("answer", question)
            Brain.rememberAssistant(question)
            awaitingDetail = true
            setActivity("confirm")
            speak(question, force = true) { afterCommand() }
            return
        }
        val arr = JSONArray()
        reply.calls.forEach { (name, args) ->
            arr.put(JSONObject().put("name", name).put("arguments", args))
        }
        val json = JSONObject()
            .put("type", "call")
            .put("success", true)
            .put("function_calls", arr)
            .put("confidence", reply.confidence)
            .toString()
        handleResponse(json)
    }

    // ------------------------------------------------------------------ on-device brain

    private fun localNeedle(text: String): String {
        NeedleBridge.nativeReset()
        // Small on-device memory: a follow-up that says "it"/"him"/"there"
        // gets the last commands as context. Groq keeps its own 3 turns.
        val followUp = localHistory.isNotEmpty() &&
            FOLLOW_UP.containsMatchIn(text)
        val prompt = if (followUp) {
            "Earlier commands: ${localHistory.joinToString(" | ")}. Now: $text"
        } else {
            text
        }
        var result = NeedleBridge.nativeComplete(prompt.take(400), 96)
        if (result.startsWith("ERROR")) {
            // A previous compaction can knock the tool prefix out. Re-init once.
            NeedleBridge.nativeInit("", ToolRegistry.needleJson(onlyCore = true))
            result = NeedleBridge.nativeComplete(prompt.take(400), 96)
        }
        localHistory.addLast(text.take(140))
        while (localHistory.size > 2) localHistory.removeFirst()
        return result
    }

    // ------------------------------------------------------------------ response handling

    private fun handleResponse(json: String) {
        val root = runCatching { JSONObject(json) }.getOrNull()
        if (root == null) {
            speak("I'm afraid I didn't catch that, sir.") { afterCommand() }
            return
        }

        if (root.optString("type") == "answer") {
            val answer = clean(root.optString("text"))
            if (answer.isNotEmpty()) {
                AuditLog.add("answer", answer)
                speak(answer) { afterCommand() }
            } else {
                speak("I'm afraid I didn't understand that, sir.") { afterCommand() }
            }
            return
        }

        val calls = parseCalls(root.optJSONArray("function_calls"))
            .sortedBy { if (it.first == "open_app") 0 else 1 }
        Log.d(TAG, "Tool calls: " + calls.joinToString { it.first })
        val confidence = root.optDouble("confidence", 0.0)

        if (!root.optBoolean("success", true) || calls.isEmpty()) {
            speak("I'm afraid I didn't understand that, sir.") { afterCommand() }
            return
        }
        if (confidence < CONF_MIN) {
            speak("I'm afraid I didn't catch that, sir.") { afterCommand() }
            return
        }

        val decisions = calls.map { it to evaluate(it) }
        val blocked = decisions.firstOrNull { it.second.risk == Risk.BLOCK }
        if (blocked != null) {
            val (call, decision) = blocked
            AuditLog.add("blocked", "${call.first}: ${decision.reason}")
            AssistantState.lastAction.value = "Blocked ${call.first}"
            speak("I can't do that. ${decision.reason}", force = true) { afterCommand() }
            return
        }

        if (AppSettings.state.value.dryRun) {
            val plan = describe(calls)
            AuditLog.add("dry", plan)
            AssistantState.lastAction.value = "Dry run: $plan"
            speak("Dry run, sir. I would $plan. Nothing was changed.", force = true) {
                afterCommand()
            }
            return
        }

        val needsConfirm = decisions.any { it.second.risk == Risk.CONFIRM } ||
            (confidence < CONF_RUN && calls.any { !ActionPolicy.isReadOnlyTool(it.first) })
        if (needsConfirm) {
            pendingAction = PendingAction(calls, describe(calls))
            startConfirmationTimeout()
            setActivity("confirm")
            speak("${describe(calls)}. Shall I proceed, sir?", force = true)
            return
        }

        runCalls(calls)
    }

    private fun evaluate(call: Pair<String, JSONObject>): Decision {
        val (name, args) = call
        val spec = ToolRegistry.get(name) ?: return Decision(Risk.BLOCK, "Unknown action.")
        val svc = JulyAccessibilityService.instance
        val facts = svc?.facts()
        val settings = AppSettings.state.value

        if (isDeviceLocked() && name !in setOf("answer_call", "decline_call")) {
            return Decision(Risk.BLOCK, "Your phone is locked.")
        }

        var decision = when (name) {
            "open_app" -> ActionPolicy.classifyOpenApp(clean(args.optString("app_name")), null)
            "click_text" -> ActionPolicy.classifyClick(
                facts?.packageName,
                clean(args.optString("text")),
                facts?.texts ?: emptyList(),
                facts?.hasPasswordField == true,
                facts?.digitButtons ?: 0
            )
            "type_text" -> ActionPolicy.classifyType(
                facts?.packageName,
                svc?.isFocusedPasswordField() == true,
                facts?.texts ?: emptyList(),
                facts?.digitButtons ?: 0,
                facts?.hasPasswordField == true
            )
            "call_contact" -> if (settings.allowCalls) Decision(Risk.CONFIRM, "")
            else Decision(Risk.BLOCK, "Calls are turned off in settings.")
            "answer_call", "decline_call" -> if (settings.allowCalls) Decision(Risk.AUTO, "")
            else Decision(Risk.BLOCK, "Calls are turned off in settings.")
            "set_alarm", "set_timer" -> Decision(Risk.AUTO, "")
            "media_control", "play_music" -> Decision(Risk.AUTO, "")
            "clear_recent_apps", "control_voice_recorder", "switch_google_account",
            "scroll_up", "download_image", "dismiss_timer", "delete_alarm" ->
                Decision(Risk.AUTO, "")
            "drive_search_and_share" -> if (args.has("make_public") &&
                args.optBoolean("make_public", false)
            ) {
                Decision(
                    Risk.CONFIRM,
                    "Making a Drive file public needs confirmation."
                )
            } else {
                Decision(Risk.AUTO, "")
            }
            "set_volume" -> Decision(Risk.AUTO, "")
            "pick_best_on_screen", "wifi_control", "audio_control",
            "brightness_control", "open_qr_scanner" -> Decision(Risk.AUTO, "")
            "quick_tile_control" -> {
                val tile = clean(args.optString("tile")).lowercase(Locale.US)
                val state = clean(args.optString("state")).lowercase(Locale.US)
                when {
                    (tile == "airplane_mode" || tile == "airplane" || tile == "flight_mode") &&
                        state in setOf("on", "enable", "enabled") ->
                        Decision(Risk.CONFIRM, "Airplane mode cuts calls and mobile data.")
                    tile == "screenshot" -> Decision(Risk.AUTO, "")
                    else -> Decision(Risk.AUTO, "")
                }
            }
            "hotspot_control" -> {
                val action = clean(args.optString("action")).lowercase(Locale.US)
                if (action in setOf("set_password", "set_limit", "set_max", "set_connections")) {
                    Decision(
                        Risk.CONFIRM,
                        "Changing hotspot credentials or the device limit needs confirmation."
                    )
                } else {
                    Decision(Risk.AUTO, "")
                }
            }
            "read_notifications" -> Decision(Risk.AUTO, "")
            "send_message", "send_whatsapp_message", "send_sms" -> messageDecision(args)
            "read_sms" -> if (hasPermission(Manifest.permission.READ_SMS)) {
                Decision(Risk.AUTO, "")
            } else {
                Decision(
                    Risk.BLOCK,
                    "I need SMS permission to read messages. Open July and allow it."
                )
            }
            "create_calendar_event", "navigate_to", "system_control" -> Decision(Risk.AUTO, "")
            else -> Decision(spec.baseRisk, "")
        }
        if (decision.risk.ordinal < spec.baseRisk.ordinal &&
            name !in MESSAGE_TOOLS
        ) {
            decision = Decision(spec.baseRisk, decision.reason)
        }
        return decision
    }

    /**
     * Messages to a saved name are fast by default; the user can turn the
     * confirmation back on in Settings. A raw unsaved phone number always asks,
     * so a misheard digit can never silently text a stranger.
     */
    private fun messageDecision(args: JSONObject): Decision {
        val contact = clean(args.optString("contact"))
        val digits = contact.count { it.isDigit() }
        val looksLikeNumber = digits >= 6 && contact.none { it.isLetter() }
        if (looksLikeNumber) {
            return Decision(Risk.CONFIRM, "This number is not a saved contact.")
        }
        return if (AppSettings.state.value.confirmBeforeSending) {
            Decision(Risk.CONFIRM, "Message confirmation is on in settings.")
        } else {
            Decision(Risk.AUTO, "")
        }
    }

    private fun parseCalls(arr: JSONArray?): List<Pair<String, JSONObject>> {
        val out = mutableListOf<Pair<String, JSONObject>>()
        if (arr == null) return out
        for (i in 0 until minOf(arr.length(), MAX_CALLS)) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.optString("name")
            if (!ToolRegistry.exists(name)) continue
            val args = c.optJSONObject("arguments") ?: JSONObject()
            out.add(name to args)
        }
        return out
    }

    private fun describe(calls: List<Pair<String, JSONObject>>): String =
        calls.joinToString(", then ") { (name, args) ->
            when (name) {
                "open_app" -> "open ${clean(args.optString("app_name"))}"
                "click_text" -> "tap ${clean(args.optString("text"))}"
                "type_text" -> "type ${clean(args.optString("text"))}"
                "send_whatsapp_message" ->
                    "send \"${clean(args.optString("message"))}\" to " +
                        "${clean(args.optString("contact"))} on WhatsApp"
                "call_contact" -> "call ${clean(args.optString("name_or_number"))}"
                "answer_call" -> "answer the call"
                "decline_call" -> "decline the call"
                "web_search" -> "search Google for ${clean(args.optString("query"))}"
                "youtube_search" -> "search YouTube for ${clean(args.optString("query"))}"
                "set_alarm" -> "set an alarm for ${args.optInt("hour")}:${args.optInt("minute").toString().padStart(2, '0')}"
                "set_timer" -> "set a timer for ${args.optInt("seconds")} seconds"
                "media_control" -> "${clean(args.optString("action"))} the music"
                "set_volume" -> "set the volume to ${args.optInt("level")} percent"
                "read_notifications" -> "read your notifications"
                "send_message" ->
                    "send \"${clean(args.optString("message"))}\" to " +
                        "${clean(args.optString("contact"))} on ${clean(args.optString("app")).ifBlank { "messages" }}"
                "ask_user" -> "ask you a question"
                "open_url" -> "open the link ${clean(args.optString("url")).take(60)}"
                "read_form" -> "read the form"
                "fill_form" -> "fill the form" +
                    clean(args.optString("profile")).let { if (it.isBlank()) "" else " with $it" }
                "submit_form" -> "submit the form"
                "send_sms" ->
                    "text \"${clean(args.optString("message"))}\" to " +
                        clean(args.optString("contact"))
                "read_sms" -> "read your newest text messages"
                "create_calendar_event" -> {
                    val title = clean(args.optString("title"))
                    val h = args.optInt("hour", -1)
                    val m = args.optInt("minute", -1)
                    if (h in 0..23) {
                        val day = clean(args.optString("day"))
                        val whenPart = (if (day.isEmpty()) "" else "$day at ") +
                            "$h:${m.coerceAtLeast(0).toString().padStart(2, '0')}"
                        "add \"$title\" to your calendar for $whenPart"
                    } else {
                        "add \"$title\" to your calendar"
                    }
                }
                "navigate_to" -> "navigate to ${clean(args.optString("destination"))}"
                "system_control" -> {
                    val target = clean(args.optString("target"))
                    val action = clean(args.optString("action"))
                    if (action.isEmpty() || action == "open") "open $target settings"
                    else "turn $target $action"
                }
                "read_screen" -> "read the screen"
                "pick_best_on_screen" -> "pick the best option on screen"
                "wifi_control" -> {
                    val action = clean(args.optString("action")).ifBlank { "status" }
                    when (action) {
                        "connect" -> "connect to ${clean(args.optString("network_name"))} Wi-Fi"
                        "status" -> "check the Wi-Fi connection"
                        else -> "turn Wi-Fi $action"
                    }
                }
                "hotspot_control" -> {
                    val action = clean(args.optString("action")).ifBlank { "configure" }
                    when (action) {
                        "set_password" -> "change the hotspot password"
                        "set_limit", "set_max", "set_connections" ->
                            "limit the hotspot to ${args.optInt("max_connections")} devices"
                        else -> "turn the hotspot $action"
                    }
                }
                "audio_control" -> {
                    val mode = clean(args.optString("mode"))
                    val stream = clean(args.optString("stream")).ifBlank { "media" }
                    when {
                        mode.isNotBlank() -> "switch to $mode mode"
                        args.has("level_percent") ->
                            "set $stream volume to ${args.optInt("level_percent")} percent"
                        else -> "change the ${clean(args.optString("delta")).ifBlank { "volume" }}"
                    }
                }
                "brightness_control" -> {
                    when {
                        args.has("auto") ->
                            if (args.optBoolean("auto")) "turn on adaptive brightness"
                            else "turn off adaptive brightness"
                        args.has("level_percent") ->
                            "set brightness to ${args.optInt("level_percent")} percent"
                        else -> "change the brightness ${clean(args.optString("delta"))}"
                    }
                }
                "open_qr_scanner" -> "open the QR scanner"
                "quick_tile_control" -> {
                    val tile = SpokenLabels.tile(clean(args.optString("tile")))
                    val state = clean(args.optString("state"))
                    if (state.isBlank() || state == "toggle") "toggle $tile"
                    else if (state == "open") "open $tile settings"
                    else "turn $tile $state"
                }
                "look_at_screen_or_camera" -> {
                    val src = clean(args.optString("source")).ifEmpty { "screen" }
                    "look at the $src"
                }
                "open_search_result" -> {
                    val target = clean(args.optString("target"))
                    if (target.isBlank()) "open result ${args.optInt("index", 1)}"
                    else "open the $target result"
                }
                "search_in_app" ->
                    "search ${clean(args.optString("app_name"))} for ${clean(args.optString("query"))}"
                "clear_recent_apps" -> {
                    val apps = args.optJSONArray("app_names")
                    val list = if (apps != null) {
                        (0 until apps.length()).mapNotNull {
                            apps.optString(it).takeIf { n -> n.isNotBlank() }
                        }
                    } else {
                        emptyList()
                    }
                    val app = clean(args.optString("app_name"))
                    when {
                        list.isNotEmpty() -> "close ${list.joinToString(" and ")} from recent apps"
                        app.isNotBlank() -> "close $app from recent apps"
                        else -> "clear all recent apps"
                    }
                }
                "delete_alarm" -> {
                    val label = clean(args.optString("label"))
                    if (args.optBoolean("delete_all", false) || label.isBlank()) "delete all alarms"
                    else "delete the $label alarm"
                }
                "control_voice_recorder" -> when (clean(args.optString("action")).lowercase()) {
                    "stop" -> "stop the voice recorder"
                    "pause" -> "pause the voice recorder"
                    "resume" -> "resume the voice recorder"
                    "save" -> "save the recording"
                    "list" -> "open your recordings"
                    "play_recent" -> "play your most recent recording"
                    "delete" -> "delete the recording"
                    "delete_all" -> "delete all recordings"
                    "favorite" -> "favorite the recording"
                    "create_category" ->
                        "create the ${clean(args.optString("category_name"))} category"
                    "select_category" ->
                        "show the ${clean(args.optString("category_name"))} category"
                    else -> "open the voice recorder and start recording"
                }
                "play_music" -> {
                    val app = clean(args.optString("app"))
                    val q = clean(args.optString("query"))
                    if (app.isBlank()) "play $q" else "play $q on $app"
                }
                "switch_google_account" ->
                    "switch Google Drive to ${clean(args.optString("account_hint"))}"
                "drive_search_and_share" -> {
                    val q = clean(args.optString("query"))
                    val contact = clean(args.optString("whatsapp_contact"))
                    if (args.optBoolean("make_public", false)) {
                        "make ${if (q.isBlank()) "this file" else "\"$q\""} viewable by anyone with the link" +
                            (if (contact.isBlank()) "" else " and share it with $contact")
                    } else {
                        "open sharing for ${if (q.isBlank()) "the open file" else "\"$q\""} in Google Drive"
                    }
                }
                "share_local_file" -> "share ${clean(args.optString("file_name"))} with " +
                    clean(args.optString("whatsapp_contact"))
                "get_device_status" -> "check your battery and device status"
                "press_back" -> "go back"
                "go_home" -> "go home"
                "scroll_down" -> "scroll down"
                "scroll_up" -> "scroll up"
                "download_image" -> "download this image"
                "dismiss_timer" -> "dismiss the timer"
                else -> "do that"
            }
        }

    private fun runCalls(calls: List<Pair<String, JSONObject>>) {
        scope.launch {
            updateStatus("Working…")
            setActivity("thinking")
            AutomationGuard.begin()
            try {
                for ((i, call) in calls.withIndex()) {
                    if (!AutomationGuard.shouldContinue()) {
                        commandAbortedByUser = true
                        AuditLog.add("aborted", "user touched the screen")
                        break
                    }
                    val ok = executeAction(call.first, call.second)
                    if (!ok) {
                        if (AutomationGuard.automationAbortedByUser) {
                            commandAbortedByUser = true
                            AuditLog.add("aborted", "user touched the screen")
                        }
                        AuditLog.add("failed", "${call.first} did not complete")
                        break
                    }
                    if (i < calls.lastIndex) delay(200)
                }
            } finally {
                AutomationGuard.end()
            }
            afterCommand()
        }
    }

    private fun afterCommand() {
        if (commandAbortedByUser) {
            commandAbortedByUser = false
            queuedSteps.clear()
            openedThisCommand = false
            lastOpenedPkg = null
            lastContactName = null
            speak("Stopped, sir. I saw you take over.", force = true)
            return
        }
        // A "then …" step keeps the app it just opened; do not reset it yet.
        if (queuedSteps.isNotEmpty()) {
            scope.launch {
                // Let the screen finish animating so the next tap looks at the
                // new page, not the old one.
                withContext(Dispatchers.IO) {
                    JulyAccessibilityService.instance?.waitForScreenSettle(3000)
                }
                delay(400)
                runNextStep()
            }
            return
        }
        openedThisCommand = false
        lastOpenedPkg = null
        lastContactName = null
        // Rolling memory only lives while a task is open. An ask_user question
        // keeps it for exactly one more turn; everything else is dropped here.
        if (awaitingDetail) {
            awaitingDetail = false
        } else {
            Brain.clearHistory()
            localHistory.clear()
        }
        if (isReady) updateStatus(defaultIdleStatus())
        setActivity(if (isReady) "listening" else "idle")
        scheduleSleep()
    }

    private fun scheduleSleep() {
        awakeJob?.cancel()
        if (!AppSettings.state.value.wakeWordRequired) {
            isAwake = true
            return
        }
        awakeJob = scope.launch {
            delay(AWAKE_MS)
            isAwake = false
            if (pendingAction == null) updateStatus(defaultIdleStatus())
        }
    }

    private fun startConfirmationTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingAction != null) {
                pendingAction = null
                speak("Very well, sir.") { afterCommand() }
            }
        }
    }

    private fun clearPending() {
        pendingAction = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    // ------------------------------------------------------------------ contact choice

    private fun handleContactChoice(text: String) {
        val pending = pendingContact
        if (pending == null) return
        if (isNo(text)) {
            clearPendingContact()
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val chosen = ContactsHelper.pick(pending.matches, text)
            ?: ordinalPick(pending.matches, text)
        if (chosen == null) {
            speak(
                "Which one? " + pending.matches.joinToString(" or ") { it.name } + ".",
                force = true
            )
            return
        }
        clearPendingContact()
        AuditLog.add("confirm", "chose ${chosen.name}")
        completeContactChoice(pending, chosen)
    }

    private fun completeContactChoice(pending: PendingContact, chosen: ContactsHelper.Match) {
        if (pending.message.isNotEmpty()) {
            scope.launch {
                when {
                    pending.channel == "sms" ->
                        sendSmsTo(chosen.number, pending.message, chosen.name)
                    pending.channel.startsWith("app:") ->
                        sendToChosen(
                            pending.channel.removePrefix("app:"),
                            chosen,
                            pending.message,
                            chosen.name
                        )
                    else -> performWhatsApp(chosen.name, pending.message, chosen.name, chosen.number)
                }
                afterCommand()
            }
        } else {
            dialNumber(chosen.number, chosen.name)
            afterCommand()
        }
    }

    private fun askContactChoice(
        matches: List<ContactsHelper.Match>,
        message: String = "",
        channel: String = "whatsapp",
        query: String = ""
    ): Boolean {
        val options = matches.take(MAX_CONTACT_CHOICES)
        val pending = PendingContact(options, message, channel)
        pendingContact = pending
        startContactChoiceTimeout()
        setActivity("confirm")
        val names = options.joinToString(", ") { it.name }
        val prompt = when {
            message.isEmpty() -> "I found $names. Which one should I call?"
            channel == "sms" -> "I found $names. Who should I text?"
            else -> "I found $names. Who should I message?"
        }

        val settings = AppSettings.state.value
        if (settings.jevEnabled && JevClient.configured() && options.size >= 2) {
            scope.launch {
                val pick = withContext(Dispatchers.IO) {
                    JevDisambiguator.pick(
                        options.map { it.name },
                        query.ifBlank { "the intended contact" },
                        context = if (message.isBlank()) "incoming call" else "sending a message"
                    )
                }
                if (pendingContact !== pending) return@launch
                val chosen = pick?.let { options.getOrNull(it.index) }
                if (chosen != null) {
                    clearPendingContact()
                    AuditLog.add("confirm", "jev chose ${chosen.name}")
                    completeContactChoice(pending, chosen)
                } else {
                    speak(prompt, force = true)
                }
            }
            return true
        }

        speak(prompt, force = true)
        return true
    }

    /** Lets the user answer "the first one" instead of saying a name. */
    private fun ordinalPick(matches: List<ContactsHelper.Match>, spoken: String): ContactsHelper.Match? {
        val words = spoken.lowercase().split(Regex("\\W+")).filter { it.isNotEmpty() }
        val index = when {
            "first" in words || "1" in words || "one" in words -> 0
            "second" in words || "2" in words || "two" in words -> 1
            "third" in words || "3" in words || "three" in words -> 2
            "fourth" in words || "4" in words || "four" in words -> 3
            else -> -1
        }
        return matches.getOrNull(index)
    }

    private fun startContactChoiceTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingContact != null) {
                clearPendingContact()
                speak("Very well, sir.", force = true) { afterCommand() }
            }
        }
    }

    private fun clearPendingContact() {
        pendingContact = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    private fun handleDriveVisibilityChoice(pending: PendingDriveChoice, text: String) {
        val lower = text.lowercase(Locale.US)
        val makePublic = when {
            lower.contains("public") || lower.contains("anyone") || isYes(text) -> true
            lower.contains("private") || lower.contains("restrict") || isNo(text) -> false
            else -> {
                clearPendingDriveChoice()
                processVoiceCommand(text)
                return
            }
        }
        clearPendingDriveChoice()
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.") { afterCommand() }
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                svc.driveFinishShareBlocking(makePublic, pending.label)
            }
            if (outcome.status == JulyAccessibilityService.DriveShareStatus.FAILED) {
                speak(outcome.message, force = true) { afterCommand() }
                return@launch
            }
            if (pending.whatsappContact.isNotBlank()) {
                val link = outcome.link ?: svc.clipboardText()
                if (link.isNullOrBlank()) {
                    speak("${outcome.message} But I couldn't read the copied link.", force = true) {
                        afterCommand()
                    }
                    return@launch
                }
                val sent = sendWhatsApp(
                    JSONObject()
                        .put("contact", pending.whatsappContact)
                        .put("message", link)
                )
                if (sent) {
                    speak("${outcome.message} I sent the link to ${pending.whatsappContact} on WhatsApp.", force = true) {
                        afterCommand()
                    }
                } else {
                    speak("${outcome.message} I couldn't send the link to ${pending.whatsappContact}, sir.", force = true) {
                        afterCommand()
                    }
                }
            } else {
                speak(outcome.message, force = true) { afterCommand() }
            }
        }
    }

    private fun startDriveChoiceTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingDriveChoice != null) {
                clearPendingDriveChoice()
                speak("Very well, sir.") { afterCommand() }
            }
        }
    }

    private fun clearPendingDriveChoice() {
        pendingDriveChoice = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    // ------------------------------------------------------------------ actions

    private suspend fun executeAction(name: String, args: JSONObject): Boolean {
        AssistantState.lastAction.value = describe(listOf(name to args))
        val svc = JulyAccessibilityService.instance
        val wantsTree = name in UI_TREE_TOOLS
        val before = if (wantsTree) svc?.diagnosticTree().orEmpty() else emptyList()
        DiagnosticLogger.action(
            diag,
            "tool",
            target = name,
            matched = true,
            reason = args.toString().take(240)
        )
        val ok = try {
            AutomationGuard.begin()
            when (name) {
            "open_app" -> openApp(args)
            "click_text" -> clickText(args)
            "highlight_on_screen" -> highlightOnScreen(args)
            "type_text" -> typeText(args)
            "send_whatsapp_message" -> sendWhatsApp(args)
            "send_message" -> sendMessage(args)
            "open_url" -> openUrl(args)
            "read_form" -> readForm()
            "fill_form" -> fillForm(args)
            "submit_form" -> submitForm()
            "call_contact" -> callContact(args)
            "answer_call" -> answerCall(true, args)
            "decline_call" -> answerCall(false, args)
            "web_search" -> searchWeb(args)
            "youtube_search" -> searchYouTube(args)
            "set_alarm" -> setAlarm(args)
            "set_timer" -> setTimer(args)
            "media_control" -> controlMedia(args)
            "set_volume" -> setVolume(args)
            "read_notifications" -> readNotifications(args)
            "send_sms" -> sendSms(args)
            "read_sms" -> readSms(args)
            "create_calendar_event" -> createCalendarEvent(args)
            "navigate_to" -> navigateTo(args)
            "system_control" -> systemControl(args)
            "clear_recent_apps" -> clearRecentApps(args)
            "control_voice_recorder" -> controlVoiceRecorder(args)
            "play_music" -> playMusic(args)
            "switch_google_account" -> switchGoogleAccount(args)
            "drive_search_and_share" -> driveSearchAndShare(args)
            "share_local_file" -> shareLocalFile(args)
            "get_device_status" -> getDeviceStatus(args)
            "search_in_app" -> searchInApp(args)
            "read_screen" -> readScreen(args)
            "look_at_screen_or_camera" -> lookAt(args)
            "pick_best_on_screen" -> pickBestOnScreen(args)
            "wifi_control" -> runQuickControl {
                quickSettings.wifi(
                    clean(args.optString("action")).ifBlank { "status" },
                    clean(args.optString("network_name")).ifBlank { null }
                )
            }
            "hotspot_control" -> runQuickControl {
                quickSettings.hotspot(
                    clean(args.optString("action")).ifBlank { "configure" },
                    clean(args.optString("password")).ifBlank { null },
                    if (args.has("max_connections")) args.optInt("max_connections") else null
                )
            }
            "audio_control" -> runQuickControl {
                quickSettings.audio(
                    clean(args.optString("mode")).ifBlank { null },
                    clean(args.optString("stream")).ifBlank { null },
                    if (args.has("level_percent")) args.optInt("level_percent") else null,
                    clean(args.optString("delta")).ifBlank { null }
                )
            }
            "brightness_control" -> runQuickControl {
                quickSettings.brightness(
                    if (args.has("level_percent")) args.optInt("level_percent") else null,
                    clean(args.optString("delta")).ifBlank { null },
                    if (args.has("auto")) args.optBoolean("auto") else null
                )
            }
            "open_qr_scanner" -> runQuickControl { quickSettings.openQrScanner() }
            "quick_tile_control" -> quickTileControl(args)
            "open_search_result" -> openSearchResult(args)
            "download_image" -> downloadImage()
            "dismiss_timer" -> dismissTimer()
            "delete_alarm" -> deleteAlarm(args)
            "save_debug_log" -> saveDebugLog()
            "press_back" -> JulyAccessibilityService.instance?.pressBack() == true
            "go_home" -> JulyAccessibilityService.instance?.goHome() == true
            "scroll_down" -> JulyAccessibilityService.instance?.scrollDown() == true
            "scroll_up" -> JulyAccessibilityService.instance?.scrollUp() == true
            else -> false
            }
        } catch (t: Throwable) {
            DiagnosticLogger.failure(
                diag, "ERROR", svc?.diagnosticTree().orEmpty(),
                error = t.message ?: t.javaClass.simpleName
            )
            false
        }
        AutomationGuard.end()
        if (wantsTree && svc != null) {
            Thread.sleep(700)
            DiagnosticLogger.uiTree(diag, "UI_TREE_BEFORE", before)
            DiagnosticLogger.uiTree(diag, "UI_TREE_AFTER", svc.diagnosticTree())
        }
        if (ok) {
            DiagnosticLogger.outcome(diag, "SUCCESS")
            rememberExecuted(name, args)
        } else {
            DiagnosticLogger.failure(
                diag, "NODE_NOT_FOUND", svc?.diagnosticTree().orEmpty()
            )
        }
        AuditLog.add(if (ok) "action" else "failed", describe(listOf(name to args)))
        return ok
    }

    /** On-demand manual snapshot for "save debug log" / "dump screen log". */
    private fun saveDebugLog(): Boolean {
        val svc = JulyAccessibilityService.instance
        val nodes = svc?.diagnosticTree().orEmpty()
        val file = DiagnosticLogger.writeManualSnapshot(
            this,
            nodes,
            svc?.currentPackage(),
            note = "Voice command: save debug log"
        )
        if (file == null) {
            speak("I couldn't save the debug report, sir.", force = true)
            return false
        }
        speak("Saved the debug report, sir.", force = true)
        return true
    }

    /** Opens an app, uses its search tab/box and submits [query]. */
    private suspend fun searchInApp(args: JSONObject): Boolean {
        val spoken = clean(args.optString("app_name"))
        val query = clean(args.optString("query"))
        if (spoken.isEmpty() || query.isEmpty()) return false
        val resolved = resolveApp(spoken) ?: run {
            speak("I'm afraid I couldn't find $spoken, sir.")
            return false
        }
        val (pkg, label) = resolved
        val decision = ActionPolicy.classifyOpenApp(label, pkg)
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        if (!launchPackage(pkg)) {
            speak("I'm afraid I couldn't open $label, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(pkg, 10_000)) return@withContext false
            svc.waitForScreenSettle(4_000)
            svc.searchInAppBlocking(query)
        }
        if (ok) speak("Searching $query on $label, sir.")
        else speak("I couldn't find the search box in $label, sir.", force = true)
        return ok
    }

    /** Opens Recents, waits for the overview, then clears all or named recent apps. */
    private suspend fun clearRecentApps(args: JSONObject): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val names = mutableListOf<String>()
        val array = args.optJSONArray("app_names")
        if (array != null) {
            for (i in 0 until array.length()) {
                array.optString(i).trim().takeIf { it.isNotEmpty() }?.let { names.add(it) }
            }
        }
        if (names.isEmpty()) {
            clean(args.optString("app_name")).ifBlank { null }?.let { names.add(it) }
        }
        val (ok, message) = withContext(Dispatchers.IO) {
            svc.clearRecentAppsBlocking(names.ifEmpty { null })
        }
        speak(message, force = true)
        return ok
    }

    /** Long-presses the open Chrome image and picks "Download image". */
    private suspend fun downloadImage(): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val (ok, message) = withContext(Dispatchers.IO) { svc.downloadImageBlocking() }
        speak(message, force = true)
        return ok
    }

    /** Dismisses a ringing or running timer through the Clock app, then taps its UI. */
    private suspend fun dismissTimer(): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        // Remember where the user was so we can put them right back after the
        // Clock app has been used to cancel.
        val previousPackage = svc.currentPackage()
        val fired = runCatching {
            startClockIntent(Intent(AlarmClock.ACTION_DISMISS_TIMER))
        }.getOrDefault(false)
        delay(500)
        // Make sure the Clock Timers UI is actually visible before looking for the button.
        if (svc.currentPackage() !in CLOCK_PACKAGES) {
            startClockIntent(Intent(AlarmClock.ACTION_SHOW_TIMERS))
            withContext(Dispatchers.IO) {
                svc.waitForPackageAny(CLOCK_PACKAGES, 4_000)
                svc.waitForScreenSettle(2_000)
            }
        } else {
            withContext(Dispatchers.IO) { svc.waitForScreenSettle(1_500) }
        }
        val tapped = withContext(Dispatchers.IO) { svc.dismissTimerBlocking() }
        if (tapped) {
            returnPreviousApp(svc, previousPackage)
            speak("Timer dismissed, sir.", force = true)
            return true
        }
        returnPreviousApp(svc, previousPackage)
        if (fired) {
            speak(
                "I sent the dismiss command, but I couldn't confirm the timer closed, sir.",
                force = true
            )
            return false
        }
        speak("I don't see a timer to dismiss, sir.", force = true)
        return false
    }

    /**
     * Launches [previousPackage] again after the Clock UI, or goes Home when the
     * user was already on their launcher / the package is not launchable.
     */
    private suspend fun returnPreviousApp(svc: JulyAccessibilityService, previousPackage: String?) {
        Thread.sleep(400)
        val pkg = previousPackage
        val returned = if (!pkg.isNullOrBlank() && pkg !in CLOCK_PACKAGES) {
            launchPackage(pkg)
        } else {
            false
        }
        if (!returned) {
            withContext(Dispatchers.IO) { svc.goHome() }
        }
        withContext(Dispatchers.IO) { svc.waitForScreenSettle(800) }
    }

    /** Deletes one named alarm or every visible alarm in the Clock app. */
    private suspend fun deleteAlarm(args: JSONObject): Boolean {
        val label = clean(args.optString("label")).ifBlank { null }
        val deleteAll = args.optBoolean("delete_all", false) || label == null
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!startClockIntent(Intent(AlarmClock.ACTION_SHOW_ALARMS))) {
            speak("I couldn't open the alarm list, sir.", force = true)
            return false
        }
        val removed = withContext(Dispatchers.IO) {
            if (!svc.waitForScreenSettle(2_000)) return@withContext 0
            Thread.sleep(700)
            svc.deleteAlarmsBlocking(label, deleteAll)
        }
        return when {
            removed <= 0 -> {
                speak(
                    if (deleteAll) "I couldn't find any alarms to delete, sir."
                    else "I couldn't find the $label alarm, sir.",
                    force = true
                )
                false
            }
            deleteAll -> {
                speak("Deleted $removed alarm${if (removed == 1) "" else "s"}, sir.", force = true)
                true
            }
            else -> {
                speak("Deleted the $label alarm, sir.", force = true)
                true
            }
        }
    }

    // ------------------------------------------------------------------ voice recorder

    private suspend fun controlVoiceRecorder(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).ifBlank { "start" }.lowercase()
        if (action == "stop") return stopExternalRecorder()
        val pkg = findRecorderPackage()
        if (pkg == null) {
            speak("I couldn't find a voice recorder app, sir.")
            return false
        }
        if (action == "start") {
            if (isPausedForExternalRecorder) {
                speak("The recorder is already running, sir.")
                return true
            }
            return startExternalRecorder(pkg)
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!ensureRecorderForeground(pkg, svc)) {
            speak("I couldn't open the voice recorder, sir.")
            return false
        }
        val fileName = clean(args.optString("file_name"))
        val target = clean(args.optString("target_name"))
        val categoryName = clean(args.optString("category_name"))
        if (action == "delete_all") {
            val removed = withContext(Dispatchers.IO) { svc.recorderDeleteAllBlocking() }
            if (removed > 0) {
                speak("Deleted $removed recording${if (removed == 1) "" else "s"}, sir.", force = true)
                return true
            }
            speak("I couldn't find any recordings to delete, sir.", force = true)
            return false
        }
        val paired = withContext(Dispatchers.IO) {
            when (action) {
                "pause" -> svc.recorderTapLabelsBlocking(
                    listOf("Pause", "Pause recording", "Pause record")
                ) to "Recording paused, sir."
                "resume" -> svc.recorderTapLabelsBlocking(
                    listOf("Resume", "Resume recording", "Continue recording")
                ) to "Recording resumed, sir."
                "save" -> svc.recorderSaveBlocking(fileName) to "Saved your recording, sir."
                "list" -> svc.recorderShowListBlocking() to "Here are your recordings, sir."
                "play_recent" -> svc.recorderPlayRecentBlocking() to
                    "Playing your most recent recording, sir."
                "delete" -> svc.recorderModifyBlocking(delete = true, targetName = target) to
                    "Recording deleted, sir."
                "favorite" -> svc.recorderModifyBlocking(delete = false, targetName = target) to
                    "Recording favorited, sir."
                "create_category" -> svc.recorderCategoryBlocking(categoryName, create = true) to
                    "Created the $categoryName category, sir."
                "select_category" -> svc.recorderCategoryBlocking(categoryName, create = false) to
                    "Showing $categoryName recordings, sir."
                else -> false to "I don't know that recorder action, sir."
            }
        }
        val ok = paired.first
        if (!ok) {
            speak("I couldn't $action the voice recorder, sir.", force = true)
            return false
        }
        if (action == "save" || action == "stop") {
            if (isPausedForExternalRecorder) {
                finishRecorderHandoff("saved", announce = false)
                speak(RECORDER_SAVED_LINES.random(), force = true)
                return true
            }
        }
        speak(paired.second, force = true)
        return true
    }

    /** Opens and settles the recorder app without touching July's microphone. */
    private suspend fun ensureRecorderForeground(
        pkg: String,
        svc: JulyAccessibilityService
    ): Boolean {
        if (svc.currentPackage() == pkg) {
            svc.allowPackage(pkg)
            return true
        }
        if (!launchPackage(pkg)) return false
        svc.allowPackage(pkg)
        return withContext(Dispatchers.IO) {
            svc.waitForPackage(pkg, 8_000) && svc.waitForScreenSettle(2_500)
        }
    }

    private suspend fun startExternalRecorder(pkg: String): Boolean {
        if (!launchPackage(pkg)) {
            speak("I couldn't open the voice recorder, sir.")
            return false
        }
        val label = appLabel(pkg)
        recorderPackage = pkg
        recorderForegroundSeen = false
        recorderStartedAt = SystemClock.elapsedRealtime()
        pauseMicForRecorder()
        val svc = JulyAccessibilityService.instance
        val tapped = withContext(Dispatchers.IO) {
            if (svc == null) {
                false
            } else {
                svc.allowPackage(pkg)
                svc.waitForPackage(pkg, 8_000)
                svc.waitForScreenSettle(3_000)
                svc.toggleRecorderBlocking(true)
            }
        }
        setActivity("recorder")
        updateStatus("Recorder Active — $label is recording")
        if (!tapped) {
            Log.w(TAG, "Recorder start button not found; it may record automatically")
        }
        startRecorderWatcher()
        return true
    }

    private suspend fun stopExternalRecorder(): Boolean {
        val svc = JulyAccessibilityService.instance
        val pkg = recorderPackage ?: findRecorderPackage()
        if (pkg != null && svc?.currentPackage() != pkg) {
            launchPackage(pkg)
            if (svc != null) {
                withContext(Dispatchers.IO) {
                    svc.allowPackage(pkg)
                    svc.waitForPackage(pkg, 6_000)
                    svc.waitForScreenSettle(2_000)
                }
            }
        }
        val ok = withContext(Dispatchers.IO) {
            svc?.toggleRecorderBlocking(false) == true
        }
        if (ok) {
            finishRecorderHandoff("stopped")
        } else {
            speak("I couldn't stop the recorder, sir.", force = true)
        }
        return ok
    }

    /** Releases July's microphone so the external recorder can own it. */
    private fun pauseMicForRecorder() {
        if (isPausedForExternalRecorder) return
        isPausedForExternalRecorder = true
        capturing = false
        systemAsrRunning = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        stopLive()
        AssistantState.hearing.value = false
        AssistantState.audioLevel.value = 0f
        setActivity("recorder")
        updateStatus("Recorder Active")
    }

    private fun startRecorderWatcher() {
        recorderWatchJob?.cancel()
        registerRecorderCallback()
        JulyAccessibilityService.onForegroundPackage = { pkg ->
            main.post {
                if (isPausedForExternalRecorder && pkg == recorderPackage) {
                    recorderForegroundSeen = true
                }
            }
        }
        recorderWatchJob = scope.launch {
            while (isPausedForExternalRecorder && running) {
                delay(700)
                val pkg = JulyAccessibilityService.instance?.currentPackage()
                if (pkg != null && pkg == recorderPackage) recorderForegroundSeen = true
                val elapsed = SystemClock.elapsedRealtime() - recorderStartedAt
                if (RecorderGate.shouldResumeAfterLeave(
                        isPausedForExternalRecorder,
                        recorderForegroundSeen,
                        pkg,
                        recorderPackage,
                        elapsed
                    )
                ) {
                    finishRecorderHandoff("left")
                    return@launch
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun registerRecorderCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                if (!isPausedForExternalRecorder) return
                val elapsed = SystemClock.elapsedRealtime() - recorderStartedAt
                if (RecorderGate.shouldResumeAfterStop(
                        isPausedForExternalRecorder,
                        configs.size,
                        elapsed
                    )
                ) {
                    main.post { finishRecorderHandoff("stopped") }
                }
            }
        }
        recorderCallback = cb
        runCatching { am.registerAudioRecordingCallback(cb, main) }
    }

    private fun unregisterRecorderCallback() {
        val cb = recorderCallback ?: return
        recorderCallback = null
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching { am.unregisterAudioRecordingCallback(cb) }
    }

    /** Resumes July's microphone after the external recording ends. */
    private fun finishRecorderHandoff(reason: String, announce: Boolean = true) {
        if (!isPausedForExternalRecorder) return
        isPausedForExternalRecorder = false
        recorderWatchJob?.cancel()
        recorderWatchJob = null
        unregisterRecorderCallback()
        JulyAccessibilityService.onForegroundPackage = null
        recorderPackage = null
        recorderForegroundSeen = false
        AuditLog.add("recorder", reason)
        if (!running) return
        val line = RECORDER_RESUME_LINES.random()
        main.postDelayed({
            if (!running) return@postDelayed
            updateStatus(defaultIdleStatus())
            setActivity("listening")
            startListeningSource()
            if (announce) speak(line, force = true)
        }, 900)
    }

    private fun findRecorderPackage(): String? {
        for (pkg in RECORDER_PACKAGES) {
            if (runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess) return pkg
        }
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { packageManager.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
        return activities.asSequence().firstOrNull { ri ->
            val label = runCatching { ri.loadLabel(packageManager).toString() }.getOrDefault("")
            label.contains("recorder", ignoreCase = true) ||
                ri.activityInfo.packageName.contains("recorder", ignoreCase = true) ||
                ri.activityInfo.packageName.contains("voicenote", ignoreCase = true)
        }?.activityInfo?.packageName
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault("the recorder")

    // ------------------------------------------------------------------ music

    private suspend fun playMusic(args: JSONObject): Boolean {
        val query = clean(args.optString("query"))
        val playlistMode = args.optBoolean("playlist", false)
        val playlistName = clean(args.optString("playlist_name"))
        if (!playlistMode && query.isBlank()) return false
        // A recording request belongs to the Voice Recorder, never a music app.
        val lowerQuery = query.lowercase(Locale.US)
        if (!playlistMode && (lowerQuery.contains("recording") ||
                lowerQuery.contains("voice note") || lowerQuery.contains("voice memo"))
        ) {
            return controlVoiceRecorder(JSONObject().put("action", "play_recent"))
        }
        val explicit = clean(args.optString("app"))
        val appName = MusicRouting.resolveMusicApp(
            explicit,
            AppSettings.state.value.defaultMusicApp
        ) { name -> resolveApp(name) != null }
        val resolved = resolveApp(appName)
        if (resolved == null) {
            speak("I couldn't find $appName, sir.")
            return false
        }
        val (pkg, label) = resolved
        val decision = ActionPolicy.classifyOpenApp(label, pkg)
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        val svc = JulyAccessibilityService.instance

        if (playlistMode) {
            return playPlaylist(pkg, label, playlistName)
        }

        // Open the app and search inside it. We deliberately do not use the
        // system media intent because Echo/YouTube often auto-play the first
        // search result, which is the wrong track.
        if (!launchPackage(pkg)) {
            speak("I couldn't open $label, sir.")
            return false
        }
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        val ok = withContext(Dispatchers.IO) {
            svc.waitForPackage(pkg, 10_000)
            svc.waitForScreenSettle(3_500)
            svc.playInAppBlocking(query, label)
        }
        if (ok) speak("Playing $query on $label, sir.")
        else speak("I opened $label but couldn't find and play \"$query\", sir.", force = true)
        return ok
    }

    /**
     * Opens the user's playlists. With one playlist it plays straight away; with
     * several and no name it asks which one and remembers the candidates.
     */
    private suspend fun playPlaylist(pkg: String, label: String, requested: String): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!launchPackage(pkg)) {
            speak("I couldn't open $label, sir.")
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        val (opened, candidates) = withContext(Dispatchers.IO) {
            svc.waitForPackage(pkg, 10_000)
            svc.waitForScreenSettle(3_000)
            svc.probePlaylistsBlocking()
        }
        if (opened) {
            speak("Playing your playlist on $label, sir.")
            return true
        }
        if (candidates.isEmpty()) {
            speak("I couldn't find any playlists in $label, sir.", force = true)
            return false
        }
        if (requested.isNotBlank()) {
            val chosen = candidates.firstOrNull { PlaylistMatch.matches(requested, it) }
            if (chosen != null) {
                val ok = withContext(Dispatchers.IO) { svc.openPlaylistBlocking(chosen) }
                if (ok) {
                    speak("Playing $chosen, sir.")
                    return true
                }
                speak("I found $chosen but couldn't start it, sir.", force = true)
                return false
            }
            speak(
                "I couldn't find the $requested playlist. I see " +
                    candidates.joinToString(", ") + ", sir.",
                force = true
            )
            return false
        }
        if (candidates.size == 1) {
            val only = candidates.first()
            val ok = withContext(Dispatchers.IO) { svc.openPlaylistBlocking(only) }
            if (ok) {
                speak("Playing $only, sir.")
                return true
            }
        }
        pendingPlaylist = PendingPlaylist(candidates, label, pkg)
        setActivity("confirm")
        speak(
            "Which playlist, sir? " + candidates.joinToString(", ") + ".",
            force = true
        )
        // Asking for clarification is a handled step, not a failed action.
        return true
    }

    private fun handlePlaylistChoice(text: String) {
        val pending = pendingPlaylist ?: return
        if (isNo(text)) {
            pendingPlaylist = null
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val chosen = pending.candidates.firstOrNull { PlaylistMatch.matches(text, it) }
            ?: ordinalPlaylist(text, pending.candidates)
        if (chosen == null) {
            speak(
                "Which one? " + pending.candidates.joinToString(", ") + ".",
                force = true
            )
            return
        }
        pendingPlaylist = null
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.", force = true)
            afterCommand()
            return
        }
        DiagnosticLogger.routeLocal(
            diag, "play_playlist", JSONObject().put("playlist_name", chosen)
        )
        scope.launch {
            val ok = withContext(Dispatchers.IO) { svc.openPlaylistBlocking(chosen) }
            if (ok) {
                speak("Playing $chosen, sir.", force = true)
                DiagnosticLogger.outcome(diag, "SUCCESS", "Playing $chosen, sir.")
            } else {
                speak("I couldn't start $chosen, sir.", force = true)
                DiagnosticLogger.failure(
                    diag, "NODE_NOT_FOUND", svc.diagnosticTree(),
                    error = "playlist did not start"
                )
            }
            afterCommand()
        }
    }

    private fun ordinalPlaylist(text: String, names: List<String>): String? {
        val t = text.lowercase(Locale.US)
        val ordinal = when {
            t.contains("first") || Regex("\\b1\\b").containsMatchIn(t) -> 1
            t.contains("second") || Regex("\\b2\\b").containsMatchIn(t) -> 2
            t.contains("third") || Regex("\\b3\\b").containsMatchIn(t) -> 3
            t.contains("fourth") || Regex("\\b4\\b").containsMatchIn(t) -> 4
            else -> 0
        }
        return names.getOrNull(ordinal - 1)
    }

    // ------------------------------------------------------------------ Google Drive

    private suspend fun switchGoogleAccount(args: JSONObject): Boolean {
        val hint = clean(args.optString("account_hint"))
        if (hint.isBlank()) {
            speak("Which account should I switch to, sir?")
            return false
        }
        val pkg = "com.google.android.apps.docs"
        if (packageManager.getLaunchIntentForPackage(pkg) == null) {
            speak("Google Drive isn't installed, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (svc.currentPackage() != pkg) {
            if (!launchPackage(pkg)) {
                speak("I couldn't open Google Drive, sir.")
                return false
            }
            svc.allowPackage(pkg)
            openedThisCommand = true
            lastOpenedPkg = pkg
            withContext(Dispatchers.IO) {
                svc.waitForPackage(pkg, 10_000)
                svc.waitForScreenSettle(3_000)
            }
        } else {
            svc.allowPackage(pkg)
        }
        val ok = withContext(Dispatchers.IO) {
            svc.driveSwitchAccountBlocking(hint)
        }
        if (ok) speak("Switched to $hint on Drive, sir.")
        else speak("I couldn't find the account $hint on Drive, sir.", force = true)
        return ok
    }

    private suspend fun shareLocalFile(args: JSONObject): Boolean {
        val fileName = clean(args.optString("file_name"))
        var contact = clean(args.optString("whatsapp_contact"))
        if (fileName.isEmpty() || contact.isEmpty()) {
            speak("I need the file name and the WhatsApp contact, sir.")
            return false
        }
        // Resolve phonetic/misspelled spoken names ("kissah" -> "Krishna")
        // before opening any app so the right chat is targeted.
        val matches = resolveContacts(contact)
        if (matches.isNotEmpty()) contact = matches.first().name
        val pkg = FILE_MANAGER_PACKAGES.firstOrNull {
            packageManager.getLaunchIntentForPackage(it) != null
        }
        if (pkg == null) {
            speak("I couldn't find a file manager on this phone, sir.")
            return false
        }
        if (!launchPackage(pkg)) {
            speak("I couldn't open the file manager, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        val ok = withContext(Dispatchers.IO) {
            svc.waitForPackage(pkg, 10_000)
            svc.waitForScreenSettle(2_500)
            svc.shareLocalFileBlocking(fileName, contact)
        }
        if (ok) {
            speak("Shared $fileName with $contact on WhatsApp, sir.", force = true)
        } else {
            speak("I couldn't share $fileName on WhatsApp, sir.", force = true)
        }
        return ok
    }

    private suspend fun driveSearchAndShare(args: JSONObject): Boolean {
        val query = clean(args.optString("query"))
        val makePublic: Boolean? = if (args.has("make_public")) {
            args.optBoolean("make_public")
        } else {
            null
        }
        val contact = clean(args.optString("whatsapp_contact"))
        val pkg = "com.google.android.apps.docs"
        if (packageManager.getLaunchIntentForPackage(pkg) == null) {
            speak("Google Drive isn't installed, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (svc.currentPackage() != pkg) {
            if (!launchPackage(pkg)) {
                speak("I couldn't open Google Drive, sir.")
                return false
            }
            svc.allowPackage(pkg)
            openedThisCommand = true
            lastOpenedPkg = pkg
            withContext(Dispatchers.IO) {
                svc.waitForPackage(pkg, 10_000)
                svc.waitForScreenSettle(3_000)
            }
        } else {
            svc.allowPackage(pkg)
        }
        val outcome = withContext(Dispatchers.IO) {
            svc.driveSearchAndShareBlocking(query, makePublic)
        }
        return when (outcome.status) {
            JulyAccessibilityService.DriveShareStatus.FAILED -> {
                speak(outcome.message, force = true)
                false
            }
            JulyAccessibilityService.DriveShareStatus.NEEDS_VISIBILITY_CHOICE -> {
                val label = query.ifBlank { "this file" }
                pendingDriveChoice = PendingDriveChoice(label, contact)
                startDriveChoiceTimeout()
                setActivity("confirm")
                awaitingDetail = true
                speak(outcome.message, force = true)
                true
            }
            JulyAccessibilityService.DriveShareStatus.PUBLIC_COPIED,
            JulyAccessibilityService.DriveShareStatus.OPENED_SHEET -> {
                if (contact.isNotBlank()) {
                    val link = outcome.link ?: svc.clipboardText()
                    if (link.isNullOrBlank()) {
                        speak("${outcome.message} But I couldn't read the copied link.", force = true)
                        return true
                    }
                    val sent = sendWhatsApp(
                        JSONObject().put("contact", contact).put("message", link)
                    )
                    if (sent) speak("${outcome.message} I sent the link to $contact on WhatsApp.", force = true)
                    else speak("${outcome.message} I couldn't send the link to $contact, sir.", force = true)
                } else {
                    speak(outcome.message, force = true)
                }
                true
            }
        }
    }

    /** Answers battery/RAM/storage questions directly, without opening Settings. */
    private fun getDeviceStatus(args: JSONObject): Boolean {
        DeviceContext.refresh(this)
        val field = clean(args.optString("field"))
        speak(DeviceContext.spoken(field), force = true)
        return true
    }

    private suspend fun openApp(args: JSONObject): Boolean {
        val spoken = clean(args.optString("app_name"))
        if (spoken.isEmpty()) return false
        val fg = JulyAccessibilityService.instance?.currentPackage()
        if (spoken.lowercase(Locale.US) in FILTER_TABS && fg in SEARCH_HOST_PACKAGES) {
            return clickText(JSONObject().put("text", spoken))
        }
        val resolved = resolveApp(spoken)
        if (resolved == null) {
            speak("I'm afraid I couldn't find $spoken, sir.")
            return false
        }
        if (lastAppAlternatives.size > 1) {
            speak(
                "I found ${lastAppAlternatives.joinToString(" and ")}. " +
                    "Which one do you mean?",
                force = true
            )
            return false
        }
        val (pkg, label) = resolved
        val decision = ActionPolicy.classifyOpenApp(label, pkg)
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        if (!launchPackage(pkg)) {
            speak("I'm afraid I couldn't open $label, sir.")
            return false
        }
        JulyAccessibilityService.instance?.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        return true
    }

    /** "Show me where X is": draw the lasso ring and describe the position. */
    private fun highlightOnScreen(args: JSONObject): Boolean {
        val target = clean(args.optString("target"))
        if (target.isEmpty()) return false
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val where = svc.highlightOnScreen(target)
        if (where == null) {
            speak("I couldn't see $target on this screen, sir.")
            return false
        }
        speak("I've circled $target, $where, sir.")
        return true
    }

    private suspend fun clickText(args: JSONObject): Boolean {
        val raw = clean(args.optString("text"))
        val target = raw.replace("contact", "", true).replace("chat", "", true).trim()
        if (target.isEmpty()) return false

        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val decision = ActionPolicy.classifyClick(svc.currentPackage(), target, svc.screenTexts())
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }

        // Optional TypeSafe Score gate on unknown web/app screens. ActionPolicy
        // stays the primary authority; this only adds an extra check.
        val settings = AppSettings.state.value
        val fg = svc.currentPackage()?.lowercase(Locale.US).orEmpty()
        val visualSurface = fg.contains("chrome") || fg.contains("browser") ||
            fg.contains("webview") || fg.contains("firefox")
        if (visualSurface && settings.jevEnabled && settings.jevSafetyGate &&
            JevClient.configured()
        ) {
            val unsafe = withContext(Dispatchers.IO) {
                JevSafetyGate.isUnsafe(svc.takeScreenshotJpeg())
            }
            if (unsafe) {
                speak(
                    "That screen looks like it has payment or password details, so I won't tap anything.",
                    force = true
                )
                return false
            }
        }

        val ok = withContext(Dispatchers.IO) {
            val tabLike = target.lowercase(Locale.US) in FILTER_TABS
            if (tabLike && svc.tapFilterTabBlocking(target)) {
                true
            } else {
                val pkg = lastOpenedPkg
                val first = if (openedThisCommand && pkg != null) {
                    svc.waitForPackage(pkg, 6000)
                    svc.clickOnTextBlocking(target, 8, allowRisky = true) ||
                        svc.searchAndClickBlocking(target)
                } else {
                    svc.clickOnTextBlocking(target, 12, allowRisky = true)
                }
                first || svc.clickResultMatching(target, allowRisky = true) ||
                    JevBoxLocator.locateAndTap(svc, target)
            }
        }
        if (!ok) speak("I'm afraid I couldn't find $target on the screen, sir.")
        else lastContactName = target
        return ok
    }

    private fun typeText(args: JSONObject): Boolean {
        val text = clean(args.optString("text"))
        if (text.isEmpty()) return false
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val (ok, reason) = svc.typeTextSafe(text)
        if (!ok) speak(reason, force = true)
        return ok
    }

    private suspend fun sendWhatsApp(args: JSONObject): Boolean {
        var contact = clean(args.optString("contact"))
        if (contact.lowercase(Locale.US) in PRONOUN_CONTACTS) {
            contact = lastContactName ?: contact
        }
        val message = clean(args.optString("message"))
        if (contact.isEmpty() || message.isEmpty()) {
            speak("I am missing the contact or the message.")
            return false
        }

        // Resolve through the people directory + fuzzy contact match so
        // "sudharson" reaches the contact saved as "Sudhar-son". This happens
        // before WhatsApp is opened, so no app ever shows the wrong chat.
        val spokenDigits = ContactsHelper.normalizeNumber(contact)
        val looksLikeNumber = contact.count { it.isDigit() } >= 6 &&
            contact.none { it.isLetter() }
        if (looksLikeNumber) {
            if (spokenDigits.length < 7) {
                speak("That number looks incomplete, sir.")
                return false
            }
            return performWhatsApp(contact, message, contact, spokenDigits)
        }

        val matches = resolveContacts(contact)
        if (matches.isEmpty()) {
            speak("I couldn't find $contact in your contacts, sir. Tell me the number.")
            return false
        }
        if (ContactsHelper.isAmbiguous(matches)) {
            return askContactChoice(matches, message, query = contact)
        }
        val best = matches.first()
        return performWhatsApp(best.name, message, contact, best.number)
    }

    /**
     * Opens the resolved chat with WhatsApp's phone-number deep link, then types
     * and sends. It never searches or scrolls the chat list.
     */
    private suspend fun performWhatsApp(
        contact: String,
        message: String,
        originalName: String = contact,
        number: String = ""
    ): Boolean {
        val digits = ContactsHelper.normalizeNumber(number)
        if (digits.length < 7) {
            speak("I don't have a usable number for $contact, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!Messaging.openWhatsAppChat(this, digits, message)) {
            speak("I could not open WhatsApp, sir.")
            return false
        }
        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
        waPackages.forEach { svc.allowPackage(it) }

        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackageAny(waPackages, 12_000)) return@withContext false
            if (!svc.waitForWhatsAppMessageBox(10_000)) return@withContext false
            svc.dismissWhatsAppDialogs()
            // Safety: make sure we really are in the right chat before typing.
            // The title is either the saved contact name or the phone number;
            // "online" and "last seen" are ignored by the header-only match.
            val candidates = listOf(contact, originalName)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.US) }
            if (!svc.whatsAppChatMatches(candidates, digits)) return@withContext false
            // The deep link usually pre-fills the box. Only type when it is
            // empty, so a successful pre-fill is never typed twice.
            if (!svc.waitForMessageText(message, 1_500)) {
                if (!svc.typeWhatsAppMessage(message).first) return@withContext false
                if (!svc.waitForMessageText(message, 3_000)) return@withContext false
            }
            if (!svc.waitForSendButton(4_000)) return@withContext false
            if (!svc.clickSendButtonBlocking(4)) return@withContext false
            if (svc.waitForWhatsAppMessageCleared(1_500)) return@withContext true
            // Retry once if WhatsApp swallowed the first click.
            svc.clickSendButtonBlocking(3) && svc.waitForWhatsAppMessageCleared(1_500)
        }
        if (ok) speak("Message delivered to $contact, sir.")
        else speak("I'm afraid I couldn't finish the message, sir. Please check WhatsApp.")
        return ok
    }

    // ------------------------------------------------------------------ any messaging app

    private suspend fun sendMessage(args: JSONObject): Boolean {
        val appName = clean(args.optString("app")).ifBlank { "whatsapp" }
        var contact = clean(args.optString("contact"))
        if (contact.lowercase(Locale.US) in PRONOUN_CONTACTS) {
            contact = lastContactName ?: contact
        }
        val message = clean(args.optString("message"))
        if (contact.isEmpty() || message.isEmpty()) {
            speak("I am missing the contact or the message, sir.")
            return false
        }
        val matches = resolveContacts(contact)
        if (matches.isEmpty()) {
            speak("I couldn't find $contact in your contacts, sir. Tell me the number.")
            return false
        }
        if (ContactsHelper.isAmbiguous(matches)) {
            return askContactChoice(matches, message, channel = "app:$appName", query = contact)
        }
        val target = matches.first()
        return sendToChosen(appName, target, message, contact)
    }

    /** Sends through a deep link, then the app's own UI, for any messaging app. */
    private suspend fun sendToChosen(
        appName: String,
        target: ContactsHelper.Match?,
        message: String,
        spokenName: String = ""
    ): Boolean {
        val name = target?.name ?: spokenName
        val app = Messaging.resolve(this, appName)
        // WhatsApp's phone link only opens the chat; it does not send. Drive the
        // chat UI so the message is genuinely delivered.
        if (app?.kind == Messaging.Kind.WHATSAPP) {
            val ok = performWhatsApp(
                target?.name ?: name,
                message,
                spokenName.ifBlank { name },
                target?.number.orEmpty()
            )
            if (ok) AuditLog.add("sent", "WhatsApp → ${target?.name ?: name}")
            return ok
        }
        if (app?.kind == Messaging.Kind.SMS && target != null) {
            return sendSmsTo(target.number, message, target.name)
        }
        return performGenericChat(appName, name, message)
    }

    /**
     * Fallback for apps without a usable deep link (Instagram, Messenger…):
     * open the app, search the contact, type the message and press Send.
     */
    private suspend fun performGenericChat(appName: String, contact: String, message: String): Boolean {
        val pkg = Messaging.packageFor(this, appName)
        if (pkg == null) {
            speak("I couldn't find $appName on this phone, sir.")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!launchPackage(pkg)) {
            speak("I couldn't open $appName, sir.")
            return false
        }
        svc.allowPackage(pkg)
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(pkg, 10_000)) return@withContext false
            if (!svc.searchAndClickBlocking(contact)) {
                svc.clickDescriptionBlocking("Search", 2)
                if (!svc.searchAndClickBlocking(contact)) return@withContext false
            }
            delay(800)
            if (!svc.typeTextSafe(message).first) return@withContext false
            delay(300)
            svc.clickSendButtonBlocking(4) || svc.clickDescriptionBlocking("Send", 4)
        }
        if (ok) speak("Message sent to $contact on $appName, sir.")
        else speak("I'm afraid I couldn't finish the message on $appName, sir.")
        return ok
    }

    // ------------------------------------------------------------------ forms

    private suspend fun openUrl(args: JSONObject): Boolean {
        val raw = clean(args.optString("url"))
        if (raw.isEmpty()) return false
        val uri = runCatching { android.net.Uri.parse(raw) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.US) !in setOf("http", "https")) {
            speak("I can only open web links, sir.")
            return false
        }
        val opened = runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.onFailure { speak("I couldn't open that link, sir.") }.getOrDefault(false)
        if (opened) {
            // Give the browser or app time to render the form before July asks
            // which profile to use.
            withContext(Dispatchers.IO) {
                JulyAccessibilityService.instance?.waitForScreenSettle(4_000)
            }
            delay(800)
        }
        return opened
    }

    private fun readForm(): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val raw = svc.formFields()
        if (raw.isEmpty()) {
            speak("I can't see a form on this screen, sir.")
            return false
        }
        formSession = FormSession(
            raw.map { FormField(it.index, it.label, it.hint, it.filled, it.sensitive) }
        )
        AuditLog.add("form", "${raw.size} fields found")
        startFormProfileChoice()
        return true
    }

    private suspend fun fillForm(args: JSONObject): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val raw = svc.formFields()
        if (raw.isEmpty()) {
            speak("I can't see a form on this screen, sir.")
            return false
        }
        val session = FormSession(
            raw.map { FormField(it.index, it.label, it.hint, it.filled, it.sensitive) }
        )
        formSession = session
        val requested = clean(args.optString("profile"))
        val all = Profiles.all()
        val chosen = when {
            requested.isNotBlank() -> Profiles.find(requested).firstOrNull()
            all.size == 1 -> all.first()
            else -> null
        }
        if (chosen == null && all.size > 1) {
            pendingFormProfileAsk = true
            speak(
                "Which profile should I use, sir — " +
                    all.joinToString(" or ") { it.label } + "?",
                force = true
            )
            return true
        }
        fillWithProfile(chosen)
        return true
    }

    private fun startFormProfileChoice() {
        val all = Profiles.all()
        when {
            all.size == 1 -> scope.launch { fillWithProfile(all.first()) }
            all.isEmpty() -> scope.launch { fillWithProfile(null) }
            else -> {
                pendingFormProfileAsk = true
                speak(
                    "Which profile should I use, sir — " +
                        all.joinToString(" or ") { it.label } + "?",
                    force = true
                )
            }
        }
    }

    /** Fills the fields this profile can supply, then asks for the rest. */
    private suspend fun fillWithProfile(profile: Profile?) {
        val session = formSession ?: return
        val svc = JulyAccessibilityService.instance
        val writable = session.plan(profile)
        val filled = withContext(Dispatchers.IO) {
            var count = 0
            for ((field, value) in writable) {
                if (svc?.fillFormField(field.index, value) == true) count++
                delay(120)
            }
            count
        }
        AuditLog.add("form", "filled $filled fields from ${profile?.label ?: "manual"}")
        val who = profile?.label
        when {
            filled > 0 && who != null ->
                speak("I filled $filled fields from $who, sir.") { continueForm() }
            filled > 0 -> speak("I filled $filled fields, sir.") { continueForm() }
            else -> continueForm()
        }
    }

    /** Asks for the next missing field, or moves to the submit confirmation. */
    private fun continueForm() {
        val session = formSession ?: return
        val next = session.nextMissing()
        if (next != null) {
            pendingFormField = next
            speak("What should I put for ${next.display}?", force = true)
            return
        }
        pendingAction = PendingAction(
            listOf("submit_form" to JSONObject()),
            "submit the form"
        )
        startConfirmationTimeout()
        speak("Shall I submit the form, sir?", force = true)
    }

    private fun handleFormAnswer(text: String) {
        val field = pendingFormField ?: return
        pendingFormField = null
        if (isNo(text)) {
            formSession = null
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val value = clean(text)
        if (value.isBlank()) {
            pendingFormField = field
            speak("Sorry, sir. What should I put for ${field.display}?", force = true)
            return
        }
        val ok = runCatching {
            JulyAccessibilityService.instance?.fillFormField(field.index, value) == true
        }.getOrDefault(false)
        if (!ok) {
            pendingFormField = field
            speak("I couldn't write that into ${field.display}, sir.", force = true)
            return
        }
        // Never log the value itself; the audit log is shared on request.
        AuditLog.add("form", "filled ${field.display}")
        main.postDelayed({ continueForm() }, 250)
    }

    private fun handleFormProfileChoice(text: String) {
        if (isNo(text)) {
            pendingFormProfileAsk = false
            formSession = null
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val all = Profiles.all()
        val chosen = Profiles.find(text).firstOrNull()
        if (chosen == null) {
            if (all.isEmpty()) {
                pendingFormProfileAsk = false
                scope.launch { fillWithProfile(null) }
            } else {
                speak(
                    "Which profile, sir — " + all.joinToString(" or ") { it.label } + "?",
                    force = true
                )
            }
            return
        }
        pendingFormProfileAsk = false
        scope.launch { fillWithProfile(chosen) }
    }

    private fun submitForm(): Boolean {
        val svc = JulyAccessibilityService.instance
        val ok = svc?.clickSubmitForm() == true
        formSession = null
        pendingFormField = null
        pendingFormProfileAsk = false
        if (ok) {
            AuditLog.add("form", "submitted")
            speak("Submitted, sir.")
        } else {
            speak("I couldn't find the submit button, sir.")
        }
        return ok
    }

    /**
     * Turns a spoken name into real contacts, using the user's aliases first
     * and fuzzy name matching second. Multiple people stay multiple people so
     * the caller can ask "which one?".
     */
    private suspend fun resolveContacts(spoken: String): List<ContactsHelper.Match> =
        withContext(Dispatchers.IO) {
            if (!ContactsHelper.hasPermission(this@AssistantService)) return@withContext emptyList()
            val found = LinkedHashMap<String, ContactsHelper.Match>()
            for (aliasName in MyPeople.find(spoken)) {
                for (match in ContactsHelper.findAll(this@AssistantService, aliasName)) {
                    found.putIfAbsent(match.number, match)
                }
            }
            if (found.isEmpty()) {
                for (match in ContactsHelper.findAll(this@AssistantService, spoken)) {
                    found.putIfAbsent(match.number, match)
                }
            }
            found.values.toList()
        }

    private suspend fun callContact(args: JSONObject): Boolean {
        if (!AppSettings.state.value.allowCalls) {
            speak("Calls are turned off in settings.")
            return false
        }
        val query = clean(args.optString("name_or_number"))
        if (query.isEmpty()) return false

        if (!ContactsHelper.hasPermission(this) && query.none { it.isDigit() }) {
            speak("I need contacts permission to find $query.", force = true)
            return false
        }

        val matches = resolveContacts(query)
        if (matches.isEmpty()) {
            speak("I'm afraid I couldn't find $query in your contacts, sir.")
            return false
        }

        // One number means no ambiguity. Read the name from the contact itself.
        val numbers = matches.map { it.number }.distinct()
        if (numbers.size == 1) {
            val best = matches.first()
            return dialNumber(best.number, best.name)
        }

        // Several people share the name: ask instead of guessing.
        AuditLog.add("confirm", "ambiguous contact: $query (${matches.size} matches)")
        return askContactChoice(matches, query = query)
    }

    private fun dialNumber(number: String, label: String): Boolean {
        if (!AppSettings.state.value.allowCalls) {
            speak("Calls are turned off in settings.", force = true)
            return false
        }
        val canCall = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val uri = Uri.parse("tel:$number")

        if (canCall) {
            val telecom = getSystemService(TelecomManager::class.java)
            val placed = runCatching {
                if (telecom == null) false
                else {
                    telecom.placeCall(uri, Bundle())
                    true
                }
            }.getOrDefault(false)
            if (placed) {
                speak("Connecting you to $label, sir.")
                return true
            }
        }

        val intent = Intent(
            if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, uri
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (!ok) {
            speak("I could not start the call.", force = true)
            return false
        }
        if (canCall) speak("Connecting you to $label, sir.")
        else speak("Opening the dialer for $label, sir.")
        return true
    }

    private suspend fun answerCall(answer: Boolean, args: JSONObject = JSONObject()): Boolean {
        if (!AppSettings.state.value.allowCalls) {
            speak("Calls are turned off in settings.")
            return false
        }
        val wantSpeaker = args.optBoolean("speaker", false)
        if (answer) {
            val telecomOk = withContext(Dispatchers.IO) {
                val granted = ContextCompat.checkSelfPermission(
                    this@AssistantService,
                    Manifest.permission.ANSWER_PHONE_CALLS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted || Build.VERSION.SDK_INT < 26) {
                    false
                } else {
                    val telecom = getSystemService(TelecomManager::class.java)
                    runCatching { telecom?.acceptRingingCall(); telecom != null }
                        .getOrDefault(false)
                }
            }
            if (!telecomOk) {
                val svc = JulyAccessibilityService.instance
                if (svc == null) {
                    speak("I couldn't answer the call, sir. Please allow phone calls.")
                    return false
                }
                val clicked = withContext(Dispatchers.IO) { svc.answerIncomingCallBlocking() }
                if (!clicked) {
                    speak("I could not find the answer button, sir.", force = true)
                    return false
                }
            }
            if (wantSpeaker) {
                // The call UI needs a moment to connect before the audio route
                // can be switched to the loudspeaker.
                withContext(Dispatchers.IO) { delay(800) }
                applySpeakerphone(true)
            }
            return true
        }

        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val ok = withContext(Dispatchers.IO) {
            val telecom = if (Build.VERSION.SDK_INT >= 28 &&
                ContextCompat.checkSelfPermission(
                    this@AssistantService,
                    Manifest.permission.ANSWER_PHONE_CALLS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                runCatching {
                    getSystemService(TelecomManager::class.java)?.endCall()
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            telecom || listOf("Decline", "Decline call", "End call", "Hang up")
                .any { svc.clickDescriptionBlocking(it, 2) }
        }
        if (!ok) speak("I could not find the call buttons.")
        return ok
    }

    /** Applies the speakerphone state without speaking, for call answering. */
    private fun applySpeakerphone(on: Boolean): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
            val wanted = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            val device = devices.firstOrNull { it.type == wanted } ?: return false
            return runCatching { am.setCommunicationDevice(device) }.getOrDefault(false)
        }
        @Suppress("DEPRECATION")
        return runCatching {
            am.isSpeakerphoneOn = on
            true
        }.getOrDefault(false)
    }

    /** Voice-controlled speakerphone toggle. */
    private fun setSpeakerphone(action: String): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val on = when (action) {
            "on", "enable" -> true
            "off", "disable" -> false
            else -> !am.isSpeakerphoneOn
        }
        val ok = applySpeakerphone(on)
        speak(
            if (ok) "Speaker ${if (on) "on" else "off"}, sir."
            else "I couldn't switch the speaker, sir.",
            force = true
        )
        return ok
    }

    private suspend fun searchWeb(args: JSONObject): Boolean {
        val query = clean(args.optString("query"))
        if (query.isEmpty()) return false
        val svc = JulyAccessibilityService.instance
        val foreground = svc?.currentPackage()
        val explicit = clean(args.optString("app")).lowercase(Locale.US)
        val chromePkg = "com.android.chrome"
        val googlePkg = "com.google.android.googlequicksearchbox"
        val googleInstalled = runCatching {
            packageManager.getPackageInfo(googlePkg, 0)
            true
        }.getOrDefault(false)
        // Chrome only when explicitly asked for or already in front. Otherwise
        // use the Google app's own search so results open in the familiar app.
        val useGoogle = when {
            explicit.contains("chrome") -> false
            explicit.contains("google") -> googleInstalled
            foreground == googlePkg -> googleInstalled
            foreground == chromePkg -> false
            else -> googleInstalled
        }
        if (!useGoogle) {
            val url = "https://www.google.com/search?q=" + URLEncoder.encode(query, "UTF-8")
            return openUrl(url, chromePkg)
        }
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!launchPackage(googlePkg)) {
            val url = "https://www.google.com/search?q=" + URLEncoder.encode(query, "UTF-8")
            return openUrl(url, chromePkg)
        }
        svc.allowPackage(googlePkg)
        openedThisCommand = true
        lastOpenedPkg = googlePkg
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(googlePkg, 10_000)) return@withContext false
            svc.waitForScreenSettle(3_000)
            svc.searchInAppBlocking(query)
        }
        if (ok) speak("Searching Google for $query, sir.")
        else speak("I couldn't search Google for $query, sir.", force = true)
        return ok
    }

    private fun searchYouTube(args: JSONObject): Boolean {
        val query = clean(args.optString("query"))
        if (query.isEmpty()) return false
        val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
        return openUrl(url, "com.google.android.youtube")
    }

    private fun setAlarm(args: JSONObject): Boolean {
        val hour = args.optInt("hour", -1)
        val minute = args.optInt("minute", -1)
        if (hour !in 0..23 || minute !in 0..59) {
            speak("I need a valid hour and minute for the alarm.", force = true)
            return false
        }
        val label = clean(args.optString("label")).ifEmpty { "July alarm" }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startClockIntent(intent)
        if (ok) speak("Alarm set for $hour:${minute.toString().padStart(2, '0')}, sir.")
        else speak("I could not reach a clock app. Please check that the Clock app is installed.", force = true)
        return ok
    }

    /**
     * Android's alarm/timer intents are implicit and some OEM clock apps only
     * answer an explicit package, so fall back through the common ones.
     */
    private fun startClockIntent(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val direct = runCatching { startActivity(intent); true }
        if (direct.isSuccess) return true
        Log.w(TAG, "Clock intent failed: ${direct.exceptionOrNull()?.message}")
        for (pkg in CLOCK_PACKAGES) {
            val installed = runCatching {
                packageManager.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
            if (!installed) continue
            val targeted = Intent(intent).setPackage(pkg)
            val explicit = runCatching { startActivity(targeted); true }
            if (explicit.isSuccess) return true
            Log.w(TAG, "Clock package $pkg failed: ${explicit.exceptionOrNull()?.message}")
        }
        return false
    }

    private fun setTimer(args: JSONObject): Boolean {
        val seconds = args.optInt("seconds", 0)
        if (seconds !in 1..86_400) {
            speak("I need a timer length between one second and one day.", force = true)
            return false
        }
        val label = clean(args.optString("label")).ifEmpty { "July timer" }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startClockIntent(intent)
        if (ok) speak("Timer started for $seconds seconds, sir.")
        else speak("I could not reach a clock app that accepts timers.", force = true)
        return ok
    }

    /** Playback keys do not need accessibility and cannot move money. */
    private fun controlMedia(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).lowercase()
        val key = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "playpause", "toggle", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "back", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> {
                speak("I only know play, pause, next, previous and stop.", force = true)
                return false
            }
        }
        // "play Spotify" opens the app first, then sends the key once it is up.
        val app = clean(args.optString("app"))
        if (app.isNotEmpty()) {
            val resolved = resolveApp(app)
            if (resolved != null && launchPackage(resolved.first)) {
                JulyAccessibilityService.instance?.allowPackage(resolved.first)
                main.postDelayed({ sendMediaKey(key) }, 1400)
                return true
            }
        }
        return sendMediaKey(key)
    }

    private fun sendMediaKey(key: Int): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            true
        }.getOrDefault(false)
    }

    private fun setVolume(args: JSONObject): Boolean {
        val level = args.optInt("level", -1)
        if (level !in 0..100) {
            speak("I need a volume between zero and one hundred.", force = true)
            return false
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val stream = when (clean(args.optString("stream")).lowercase()) {
            "ring", "ringer", "notification" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream)
        val target = (max * level / 100f).roundToInt().coerceIn(0, max)
        val ok = runCatching { am.setStreamVolume(stream, target, 0); true }.getOrDefault(false)
        if (ok) speak("Volume set to $level percent, sir.")
        else speak("I could not change the volume.", force = true)
        return ok
    }

    private fun readNotifications(args: JSONObject): Boolean {
        if (!JulyNotificationListener.isEnabled(this)) {
            speak(
                "Turn on notification access for July in Settings, then ask me again.",
                force = true
            )
            return false
        }
        val count = args.optInt("count", 3).coerceIn(1, 8)
        val entries = NotificationStore.unread().takeLast(count)
        if (entries.isEmpty()) {
            speak("You have no new notifications I can read.", force = true)
            return true
        }
        val spoken = entries.reversed().joinToString(". ") {
            NotificationPolicy.summary(it.appName, it.title, it.text)
        }
        speak(spoken.take(700))
        AuditLog.add("action", "read ${entries.size} notifications")
        return true
    }

    // ------------------------------------------------------------------ SMS

    private suspend fun sendSms(args: JSONObject): Boolean {
        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            speak("I need SMS permission to send that. Open July and allow it.", force = true)
            return false
        }
        var contact = clean(args.optString("contact"))
        if (contact.lowercase(Locale.US) in PRONOUN_CONTACTS) {
            contact = lastContactName ?: contact
        }
        val message = clean(args.optString("message"))
        if (contact.isEmpty() || message.isEmpty()) {
            speak("I am missing the contact or the message.", force = true)
            return false
        }

        val digits = contact.filter { it.isDigit() }
        if (digits.length >= 7 && contact.none { it.isLetter() }) {
            return sendSmsTo(ContactsHelper.normalizeNumber(contact), message, digits)
        }

        val matches = resolveContacts(contact)
        if (ContactsHelper.isAmbiguous(matches)) {
            return askContactChoice(matches, message, channel = "sms", query = contact)
        }
        if (matches.isEmpty()) {
            speak("I'm afraid I couldn't find $contact in your contacts, sir.")
            return false
        }
        val best = matches.first()
        return sendSmsTo(best.number, message, best.name)
    }

    @Suppress("DEPRECATION")
    private fun sendSmsTo(number: String, message: String, label: String): Boolean {
        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            speak("I need SMS permission to send that.", force = true)
            return false
        }
        val normalized = ContactsHelper.normalizeNumber(number).ifBlank { number }
        val sms = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        } ?: return false
        val ok = runCatching {
            val parts = sms.divideMessage(message)
            sms.sendMultipartTextMessage(normalized, null, parts, null, null)
            true
        }.onFailure { Log.e(TAG, "SMS failed", it) }.getOrDefault(false)
        if (ok) speak("Message sent to $label, sir.")
        else speak("I'm afraid the message did not send, sir.", force = true)
        return ok
    }

    private fun readSms(args: JSONObject): Boolean {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            speak("I need SMS permission to read messages. Open July and allow it.", force = true)
            return false
        }
        val count = args.optInt("count", 2).coerceIn(1, 5)
        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )
        val out = mutableListOf<String>()
        var skipped = 0
        runCatching {
            contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < count) {
                    val sender = c.getString(0) ?: ""
                    val body = c.getString(1) ?: ""
                    if (body.isBlank()) continue
                    // Codes, bank alerts and password messages never leave the
                    // phone, even when the user asks to read SMS.
                    if (NotificationPolicy.isSensitiveMessage(sender, body)) {
                        skipped++
                        continue
                    }
                    out.add(NotificationPolicy.summary(sender.ifBlank { "Unknown" }, "", body))
                }
            }
        }.onFailure { Log.e(TAG, "SMS read failed", it) }
        if (out.isEmpty()) {
            speak(
                if (skipped > 0) "The newest messages look private, sir, so I won't read them."
                else "You have no text messages I can read, sir.",
                force = true
            )
            return skipped == 0
        }
        speak(out.joinToString(". ").take(600))
        AuditLog.add("action", "read ${out.size} SMS")
        return true
    }

    // ------------------------------------------------------------------ calendar

    private fun createCalendarEvent(args: JSONObject): Boolean {
        val title = clean(args.optString("title"))
        if (title.isEmpty()) {
            speak("I need a title for the event, sir.", force = true)
            return false
        }
        val cal = java.util.Calendar.getInstance()
        val day = clean(args.optString("day")).lowercase(Locale.US)
        if (day == "tomorrow" || day == "tmrw") cal.add(java.util.Calendar.DAY_OF_MONTH, 1)

        var hour = args.optInt("hour", -1)
        var minute = args.optInt("minute", -1)
        if (hour !in 0..23) {
            // No time given: start at the next whole hour.
            cal.add(java.util.Calendar.HOUR_OF_DAY, 1)
            cal.set(java.util.Calendar.MINUTE, 0)
            hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            minute = 0
        }
        if (minute !in 0..59) minute = 0
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
        cal.set(java.util.Calendar.MINUTE, minute)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        if (day.isEmpty() && cal.timeInMillis <= System.currentTimeMillis()) {
            cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        }
        val duration = args.optInt("duration_minutes", 60).coerceIn(15, 1440)
        val end = cal.timeInMillis + duration * 60_000L

        val intent = Intent(Intent.ACTION_INSERT)
            .setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (ok) {
            val dayWord = if (day == "tomorrow" || day == "tmrw") "tomorrow" else "today"
            speak(
                "I've opened your calendar for \"$title\", $dayWord at " +
                    "$hour:${minute.toString().padStart(2, '0')}, sir."
            )
        } else {
            speak("I'm afraid I couldn't reach a calendar app, sir.", force = true)
        }
        return ok
    }

    // ------------------------------------------------------------------ maps & system

    private fun navigateTo(args: JSONObject): Boolean {
        val destination = clean(args.optString("destination"))
        if (destination.isEmpty()) return false
        val encoded = URLEncoder.encode(destination, "UTF-8")
        val mapPkg = "com.google.android.apps.maps"
        val installed = isPackageInstalled(mapPkg)
        val uri = if (installed) {
            Uri.parse("google.navigation:q=$encoded")
        } else {
            Uri.parse("geo:0,0?q=$encoded")
        }
        var intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (installed) intent = intent.setPackage(mapPkg)
        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (ok) {
            speak("Navigating to $destination, sir.")
            JulyAccessibilityService.instance?.allowPackage(mapPkg)
        } else {
            speak("I'm afraid I couldn't open a maps app, sir.", force = true)
        }
        return ok
    }

    private suspend fun systemControl(args: JSONObject): Boolean {
        val target = clean(args.optString("target")).lowercase(Locale.US)
        val action = clean(args.optString("action")).lowercase(Locale.US)
        return when (target) {
            "flashlight", "torch", "light" -> setTorch(action)
            "dnd", "do not disturb" -> setDoNotDisturb(action)
            "silent" -> runQuickControl { quickSettings.audio(mode = "silent") }
            "vibrate" -> runQuickControl { quickSettings.audio(mode = "vibrate") }
            "wifi", "wi-fi" ->
                if (action == "on" || action == "off") {
                    runQuickControl { quickSettings.wifi(action) }
                } else {
                    openSystemPanel("wifi")
                }
            "hotspot", "tethering", "tether" ->
                if (action == "on" || action == "off") {
                    runQuickControl { quickSettings.hotspot(action) }
                } else {
                    openHotspotSettingsPublic()
                }
            "brightness", "screen brightness" -> runQuickControl {
                quickSettings.brightness(delta = if (action == "on" || action == "up") "up" else "down")
            }
            "location", "gps", "mobile_data", "mobile data", "airplane", "airplane_mode",
            "auto_rotate", "rotation", "dark_mode", "dark mode", "battery_saver",
            "battery saver", "night_light", "night light", "nfc", "screenshot" ->
                quickTileControl(
                    JSONObject()
                        .put("tile", target.replace(' ', '_'))
                        .put("state", if (action.isBlank()) "open" else action)
                )
            "qr", "qr_code", "qr scanner" -> runQuickControl { quickSettings.openQrScanner() }
            "bluetooth", "bt" ->
                if (action == "on" || action == "off") {
                    quickTileControl(JSONObject().put("tile", "bluetooth").put("state", action))
                } else {
                    openSystemPanel("bluetooth")
                }
            "sound", "volume", "ring" -> openSystemPanel("sound")
            "speaker", "speakerphone", "audio", "loudspeaker" -> setSpeakerphone(action)
            else -> {
                speak(
                    "I can control Wi-Fi, hotspot, Bluetooth, sound, brightness, location, " +
                        "mobile data, airplane mode, Do Not Disturb, the torch and more, sir.",
                    force = true
                )
                false
            }
        }
    }

    private suspend fun openHotspotSettingsPublic(): Boolean =
        runQuickControl { quickSettings.hotspot("configure") }

    private fun setTorch(action: String): Boolean {
        val cm = getSystemService(CameraManager::class.java) ?: return false
        val id = runCatching {
            cm.cameraIdList.firstOrNull { cameraId ->
                val chars = cm.getCameraCharacteristics(cameraId)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
        if (id == null) {
            speak("This phone does not have a usable flashlight, sir.", force = true)
            return false
        }
        val on = when (action) {
            "on", "enable" -> true
            "off", "disable" -> false
            else -> !torchOn
        }
        val ok = runCatching { cm.setTorchMode(id, on); true }.getOrDefault(false)
        if (ok) {
            torchOn = on
            speak(if (on) "Torch on, sir." else "Torch off, sir.")
        } else {
            speak("I couldn't switch the torch, sir.", force = true)
        }
        return ok
    }

    private fun setDoNotDisturb(action: String): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.isNotificationPolicyAccessGranted) {
            speak(
                "I need Do Not Disturb access, sir. I'm opening the setting for you.",
                force = true
            )
            runCatching {
                startActivity(
                    Intent(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return false
        }
        val on = when (action) {
            "on", "enable" -> true
            "off", "disable" -> false
            else -> nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL
        }
        val filter = if (on) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY
        } else {
            NotificationManager.INTERRUPTION_FILTER_ALL
        }
        val ok = runCatching { nm.setInterruptionFilter(filter); true }.getOrDefault(false)
        if (ok) speak(if (on) "Do Not Disturb on, sir." else "Do Not Disturb off, sir.")
        else speak("I couldn't change Do Not Disturb, sir.", force = true)
        return ok
    }

    private fun openSystemPanel(panel: String): Boolean {
        val intent = when (panel) {
            "wifi" -> if (Build.VERSION.SDK_INT >= 29) {
                Intent(AndroidSettings.Panel.ACTION_WIFI)
            } else {
                Intent(AndroidSettings.ACTION_WIFI_SETTINGS)
            }
            "bluetooth" -> Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)
            else -> Intent(AndroidSettings.ACTION_SOUND_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (ok) speak("Opening ${panel} settings, sir.")
        else speak("I couldn't open ${panel} settings, sir.", force = true)
        return ok
    }

    private fun openUrl(url: String, preferredPkg: String?): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        preferredPkg?.let { JulyAccessibilityService.instance?.allowPackage(it) }
        return ok
    }

    private suspend fun readScreen(
        args: JSONObject,
        allowVisionFallback: Boolean = true
    ): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (ActionPolicy.screenIsSensitive(svc.currentPackage(), svc.screenTexts())) {
            speak("That screen looks like it has private payment or login details, so I won't read it.", force = true)
            return false
        }
        val max = args.optInt("max_lines", 5).coerceIn(1, 15)
        val lines = svc.readScreenTexts(max)
        val joined = lines.joinToString(". ").take(600)
        // Gallery/photo screens carry almost no text, and near-empty reads mean
        // the answer lives in the pixels: use screenshot vision instead.
        val fg = svc.currentPackage()
        val visualScreen = fg != null && GALLERY_PACKAGES.any { fg == it }
        if (allowVisionFallback && (visualScreen || joined.length < 15)) {
            return lookAt(
                JSONObject()
                    .put("source", "screen")
                    .put("question", "Describe what is visible on this screen.")
            )
        }
        if (joined.isEmpty()) {
            speak("I cannot read anything on this screen.")
            return false
        }
        speak(joined)
        return true
    }

    /**
     * Screen/camera vision. Sensitive screens are refused before any frame is
     * captured. A failed screen capture or Gemini call degrades to reading the
     * visible text, exactly like the existing read_screen tool.
     */
    private suspend fun lookAt(args: JSONObject): Boolean {
        val source = VisionHelper.parseSource(args.optString("source"))
        val question = clean(args.optString("question"))
            .ifBlank { "What is in this view?" }
        val svc = JulyAccessibilityService.instance
        if (source == VisionHelper.Source.SCREEN) {
            if (svc == null) {
                speak("Please turn on the accessibility service first.")
                return false
            }
            if (ActionPolicy.screenIsSensitive(svc.currentPackage(), svc.screenTexts())) {
                speak(
                    "That screen looks like it has private payment or login details, " +
                        "so I won't look at it.",
                    force = true
                )
                return false
            }
        }
        setActivity("thinking")
        return when (val result = VisionHelper.describe(this, source, question)) {
            is VisionHelper.Result.Ok -> {
                speak(result.text, force = true)
                true
            }
            is VisionHelper.Result.Fail -> {
                if (source == VisionHelper.Source.SCREEN) {
                    readScreen(JSONObject().put("max_lines", 5), allowVisionFallback = false)
                } else {
                    speak(result.message, force = true)
                    false
                }
            }
        }
    }

    /**
     * Jev Choice over the current screen: ranks visible candidates and speaks a
     * natural recommendation. Falls back to the first candidate when no key is
     * configured or the call fails.
     */
    private suspend fun pickBestOnScreen(args: JSONObject): Boolean {
        val svc = JulyAccessibilityService.instance
        val criteria = clean(args.optString("criteria"))
            .ifBlank { "Best visual composition, clarity and usefulness for this phone" }
        val image = withContext(Dispatchers.IO) { svc?.takeScreenshotJpeg() }

        val candidates = mutableListOf<String>()
        val provided = args.optJSONArray("options")
        if (provided != null) {
            for (i in 0 until provided.length()) {
                provided.optString(i).trim().takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
            }
        }
        if (candidates.size < 2 && svc != null) {
            val visible = withContext(Dispatchers.IO) { svc.screenTexts(40) }
                .filter { it.length in 3..60 && !it.startsWith("http", true) }
                .distinct()
            candidates.addAll(visible.take(8))
        }
        if (candidates.size < 2) {
            candidates.clear()
            candidates.addAll(
                listOf(
                    "Option 1 (top-left)", "Option 2 (top-right)",
                    "Option 3 (bottom-left)", "Option 4 (bottom-right)"
                )
            )
        }

        val choice = withContext(Dispatchers.IO) {
            JevClient.choose(
                input = "The user asks: \"${clean(args.optString("question")).ifBlank { "Which option is best?" }}\"",
                options = candidates,
                criteria = criteria,
                imageJpeg = image
            )
        }
        val chosen = choice?.let { candidates.getOrNull(it.index) } ?: candidates.first()
        lastPickedOption = chosen
        val confidence = choice?.let { (it.confidence * 100).toInt() } ?: 0
        val reason = choice?.reason?.take(160).orEmpty()
        val spoken = buildString {
            append("I'd go with $chosen, sir")
            if (reason.isNotBlank()) {
                append(" — ")
                append(reason.trim().trimEnd('.'))
            } else if (choice == null) {
                append(" — that looks like the strongest choice")
            }
            if (confidence > 0) append(" ($confidence percent sure)")
            append(". Shall I open it?")
        }
        speak(spoken, force = true)
        return true
    }

    private suspend fun runQuickControl(
        block: () -> QuickSettingsController.Outcome
    ): Boolean {
        val outcome = withContext(Dispatchers.IO) { block() }
        if (outcome.message.isNotBlank()) speak(outcome.message, force = !outcome.ok)
        return outcome.ok
    }

    private suspend fun quickTileControl(args: JSONObject): Boolean {
        val tile = clean(args.optString("tile"))
        if (tile.isBlank()) {
            speak("Which toggle should I change, sir?")
            return false
        }
        val state = clean(args.optString("state")).ifBlank { "toggle" }
        if (tile.equals("torch", true) || tile.equals("flashlight", true)) {
            return setTorch(if (state.equals("off", true)) "off" else "on")
        }
        val value = if (args.has("value")) args.optInt("value") else null
        return runQuickControl { quickSettings.quickTile(tile, state, value) }
    }

    private suspend fun openSearchResult(args: JSONObject): Boolean {        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val index = args.optInt("index", 1).coerceIn(1, 20)
        val target = clean(args.optString("target"))
        val decision = ActionPolicy.classifyClick(
            svc.currentPackage(), target.ifBlank { "result $index" }, svc.screenTexts()
        )
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        val ok = withContext(Dispatchers.IO) {
            if (target.isNotBlank()) {
                svc.clickResultMatching(target, allowRisky = true) ||
                    svc.clickOnTextBlocking(target, 4, allowRisky = true) ||
                    svc.clickNthResult(index, allowRisky = true)
            } else {
                svc.clickNthResult(index, allowRisky = true)
            }
        }
        if (!ok) speak("I could not open ${target.ifBlank { "result $index" }}.")
        return ok
    }

    private fun launchPackage(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    private var lastAppAlternatives: List<String> = emptyList()

    private fun resolveApp(query: String): Pair<String, String>? {
        var q = query.lowercase().trim()
        for (prefix in listOf("go to ", "open ", "launch ", "start ", "the ")) {
            if (q.startsWith(prefix)) q = q.removePrefix(prefix).trim()
        }
        // "open the clock app and go to alarms" → the Clock app.
        if (q.contains("clock") || q.contains("alarm")) q = "clock"
        lastAppAlternatives = emptyList()
        ALLOWED_APPS[q]?.let { pkg ->
            val label = runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(query)
            return pkg to label
        }

        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { packageManager.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())

        var best: Pair<String, String>? = null
        var bestScore = 0.0
        var secondScore = 0.0
        var secondLabel = ""
        for (ri in activities) {
            val label = runCatching { ri.loadLabel(packageManager).toString() }.getOrDefault("")
            if (label.isBlank()) continue
            val pkg = ri.activityInfo.packageName
            if (ActionPolicy.isSensitivePackage(pkg) || ActionPolicy.isSensitiveAppName(label)) continue

            val l = label.lowercase()
            // Never guess from 1–2 letters; "T" matches too much.
            if (q.length < 3 && l != q) continue
            val score = when {
                l == q -> 1.0
                l.startsWith(q) -> 0.92
                l.contains(q) -> 0.8
                q.length >= 4 && q.contains(l) -> 0.7
                else -> 0.0
            }
            if (score > bestScore) {
                secondScore = bestScore
                secondLabel = best?.second ?: ""
                bestScore = score
                best = pkg to label
            } else if (score > secondScore && label != best?.second) {
                secondScore = score
                secondLabel = label
            }
        }
        val picked = best.takeIf { bestScore >= 0.7 }
        if (picked != null && secondScore >= 0.7 && bestScore - secondScore < 0.08) {
            lastAppAlternatives = listOf(picked.second, secondLabel)
        }
        return picked
    }

    // ------------------------------------------------------------------ security helpers

    private fun isDeviceLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun clean(s: String): String =
        s.filter { !it.isISOControl() }.trim().take(MAX_ARG_LEN)

    private fun words(t: String) = t.replace("'", "").split(Regex("\\W+")).filter { it.isNotEmpty() }

    private fun isYes(t: String) = words(t).any { it in YES_WORDS }

    private fun isNo(t: String) = words(t).any { it in NO_WORDS }

    private fun stripWake(text: String): String {
        val m = wakePattern().find(text) ?: return text
        if (m.range.first > 6) return text
        return text.substring(m.range.last + 1).trim(' ', ',', '.', '!', '?')
    }

    /**
     * The default matcher tolerates the usual mishearings of "july". A custom
     * phrase wakes on its last word (the assistant's name), so "jarvis" works
     * without keeping "hey july" alive.
     */
    private fun wakePattern(): Regex {
        val phrase = AppSettings.state.value.customWakePhrase.trim().lowercase(Locale.US)
        if (phrase.isEmpty() || phrase == "july" || phrase == "hey july") return WAKE
        val name = phrase.split(Regex("\\s+")).last().trim()
        if (name.length < 3) return WAKE
        return Regex("\\b${Regex.escape(name)}\\b", RegexOption.IGNORE_CASE)
    }

    companion object {
        private const val TAG = "JulyAssistant"
        private const val CHANNEL_ID = "july_listening"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "com.july.assistant.STOP"
        const val ACTION_INTERRUPT = "com.july.assistant.INTERRUPT"
        const val ACTION_PTT_DOWN = "com.july.assistant.PTT_DOWN"
        const val ACTION_PTT_UP = "com.july.assistant.PTT_UP"
        const val ACTION_CONFIRM = "com.july.assistant.CONFIRM"
        const val ACTION_CANCEL = "com.july.assistant.CANCEL"
        const val ACTION_TEST_VOICE = "com.july.assistant.TEST_VOICE"
        const val ACTION_TEST_LOCAL_VOICE = "com.july.assistant.TEST_LOCAL_VOICE"
        const val EXTRA_VOICE_LANG = "voice_lang"

        // Female-voice hints. Google sometimes appends "#female_1"; Samsung
        // uses f00/m00; a few engines use short names or a plain token.
        private val FEMALE_VOICE_HINTS = listOf(
            "aditi", "veena", "kalpana", "heera", "swara", "ananya", "maya",
            "tae", "tah"
        )
        private val MALE_VOICE_HINTS = listOf("man", "ravi", "kumar", "tag", "tai")
        private val FEMALE_SUFFIX = Regex("(^|[-_#])f\\d{1,2}([-_#]|$)")
        private val MALE_SUFFIX = Regex("(^|[-_#])m\\d{1,2}([-_#]|$)")

        private const val SAMPLE_RATE = 16000
        private const val FRAME = 320 // 20 ms
        private const val AWAKE_MS = 15_000L
        private const val CONFIRM_TIMEOUT_MS = 20_000L
        private const val CONF_RUN = 0.7
        private const val CONF_MIN = 0.4
        private const val MAX_CALLS = 5
        private const val MAX_ARG_LEN = 300
        private const val MAX_CAPTURE_RETRIES = 5
        private const val MAX_CONTACT_CHOICES = 4

        private val PLAYBACK_COMMAND = Regex(
            "\\b(pause|stop|play|resume|next|previous|skip|volume|mute|unmute|" +
                "set volume|dismiss|snooze|cancel|timer|alarm|turn off july|stop july|" +
                "july stop)\\b",
            RegexOption.IGNORE_CASE
        )

        private val FILE_MANAGER_PACKAGES = listOf(
            "com.google.android.apps.nbu.files",
            "com.android.documentsui",
            "com.mi.android.globalFileexplorer",
            "com.coloros.filemanager",
            "com.sec.android.app.myfiles",
            "com.oneplus.filemanager",
            "com.huawei.hidisk"
        )

        private val RECORDER_PACKAGES = listOf(
            "com.sec.android.app.voicenote",
            "com.google.android.apps.recorder",
            "com.miui.soundrecorder",
            "com.oneplus.soundrecorder",
            "com.coloros.soundrecorder",
            "com.android.soundrecorder",
            "com.huawei.soundrecorder"
        )

        private val RECORDER_RESUME_LINES = listOf(
            "I hope you had a good recording, sir.",
            "Done with your dubbing session, sir? What's next?",
            "Masterpiece captured, sir. At your service."
        )

        private val RECORDER_SAVED_LINES = listOf(
            "Recording saved, sir. A masterpiece, I'm sure.",
            "Safely stored, sir. The world may now hear it.",
            "Saved and filed away, sir. Discretion assured."
        )

        private val FILTER_TABS = setOf(
            "all", "images", "videos", "news", "shopping", "maps", "books", "web"
        )

        private val SEARCH_HOST_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox",
            "com.android.chrome"
        )

        private val GALLERY_PACKAGES = setOf(
            "com.google.android.apps.photos",
            "com.sec.android.gallery3d",
            "com.miui.gallery",
            "com.oneplus.gallery",
            "com.coloros.gallery3d"
        )

        /** Messaging tools whose risk is decided per-argument by messageDecision(). */
        private val MESSAGE_TOOLS = setOf(
            "send_message", "send_whatsapp_message", "send_sms"
        )

        private val PRONOUN_CONTACTS = setOf(
            "him", "her", "them", "the contact", "contact", "this person", "that person"
        )

        @Volatile private var modelReady = false

        private const val KEYWORDS =
            "Hey July\nJuly\nWhatsApp\nInstagram\nYouTube\nChrome\nCamera\nSettings\n" +
                "Google\nCall\nMessage\nSearch\nPlay\nOpen\nAlarm\nTimer\nMusic"

        private val WAKE = Regex("\\b(july|julie|julia|jully|joly|juli)\\b|ஜூலை|ஜூலி")

        private val COMMAND_START = Regex(
            "^\\s*(open|click|tap|type|send|text|sms|call|message|search|play|read|answer|decline|go|scroll|set|pause|stop|next|previous|navigate|add|remind|turn|torch|whatsapp)\\b"
        )

        private val REPEAT_COMMAND = Regex(
            "\\b(again|do that again|repeat that|same thing|once more)\\b",
            RegexOption.IGNORE_CASE
        )

        private val FOLLOW_UP = Regex(
            "\\b(it|that|this|him|her|them|there|again|same|previous)\\b",
            RegexOption.IGNORE_CASE
        )

        private val BARE_FOLLOW_UP = Regex(
            "^(?:just\\s+|please\\s+)?(?:turn|switch)\\s+" +
                "(?:(?:it|that|them|the\\s+(?:torch|flashlight|light))\\s+)?(on|off)$",
            RegexOption.IGNORE_CASE
        )

        private val YES_WORDS = setOf(
            "yes", "yeah", "yep", "yup", "sure", "ok", "okay", "confirm",
            "correct", "please", "do", "go", "ahead", "send",
            "ஆம்", "ஆமாம்", "சரி", "ஒப்பு", "அனுப்பு"
        )

        private val NO_WORDS = setOf(
            "no", "nope", "nah", "cancel", "stop", "don't", "dont", "not", "never",
            "இல்லை", "வேண்டாம்", "ரத்து", "நிறுத்து"
        )

        private val ALLOWED_APPS = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "browser" to "com.android.chrome",
            "camera" to "com.sec.android.app.camera",
            "settings" to "com.android.settings"
        )

        private val CLOCK_PACKAGES = listOf(
            "com.google.android.deskclock",
            "com.android.deskclock",
            "com.sec.android.app.clockpackage",
            "com.coloros.alarmclock",
            "com.oplus.alarmclock",
            "com.oplus.deskclock",
            "com.heytap.clock",
            "com.miui.clock",
            "com.oneplus.clock",
            "com.oneplus.deskclock",
            "com.vivo.clock",
            "com.transsion.clock"
        )
    }
}
