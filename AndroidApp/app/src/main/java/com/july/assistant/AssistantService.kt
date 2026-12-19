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
import android.content.ContentUris
import android.content.ContentValues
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
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import android.provider.Telephony
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.telephony.SmsManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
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
    @Volatile private var speechUnavailableNotified = false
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
    private var pendingWhatsAppChoice: PendingWhatsAppChoice? = null
    private var pendingDial: PendingDial? = null
    private var pendingMaps: MapsAssistant.PendingNavigation? = null
    private var pendingAiQuery: PendingAiQuery? = null
    private var pendingSim: PendingSimChoice? = null
    private var pendingGmailCompose: PendingGmailCompose? = null
    private var pendingPlaylist: PendingPlaylist? = null
    private var pendingAppChoice: PendingAppChoice? = null
    private var pendingRecorderSource: PendingRecorderSource? = null
    private var pendingRecorderDelete: PendingRecorderDelete? = null
    private var pendingCalendarDelete: PendingCalendarDelete? = null
    private var lastCalendarDate: java.util.Calendar? = null
    private var lastWhatsAppContact: String = ""
    private var diag: DiagnosticLogger.CommandContext? = null

    private val UI_TREE_TOOLS = setOf(
        "open_app", "click_text", "type_text", "open_url", "fill_form", "submit_form",
        "search_in_app", "open_social_messages", "browser_tab",
        "youtube_search", "web_search", "open_search_result",
        "switch_google_account", "drive_search_and_share", "share_local_file",
        "wifi_control", "hotspot_control", "brightness_control", "audio_control",
        "open_qr_scanner", "quick_tile_control", "control_voice_recorder",
        "download_image", "dismiss_timer", "delete_timer", "delete_alarm", "set_alarm", "set_timer",
        "play_music", "create_calendar_event", "calendar_action", "navigate_to", "look_at_screen_or_camera",
        "pick_best_on_screen", "read_screen", "read_form", "send_whatsapp_message",
        "send_message", "send_sms", "call_contact", "whatsapp_action", "camera_control",
        "youtube_channel"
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

    /** True while a multi-step command that mentions Gmail is still running. */
    private var chainGmailTarget = false

    private var systemAsr: SpeechRecognizer? = null
    private var systemAsrFailures = 0
    @Volatile private var systemAsrRunning = false
    private var lastSettings: Settings? = null
    private var preferredEngine: String? = null
    private var fellBackToSystemTts = false
    private var activeLocale: Locale? = null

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

    // Phone-call handling.
    @Volatile private var ringing = false
    @Volatile private var inCall = false
    @Volatile private var isPausedForCall = false
    @Volatile private var callListeningUntil = 0L
    private var phoneStateListener: PhoneStateListener? = null
    /** Ring level saved before "mute the call", restored when the call ends. */
    private var silencedRingerVolume = -1

    /** True while an ask_user question is waiting for the user's next words. */
    private var awaitingDetail = false

    private data class PendingAction(
        val calls: List<Pair<String, JSONObject>>,
        val description: String
    )

    private data class PendingContact(
        val matches: List<ContactsHelper.Match>,
        val message: String,
        val channel: String = "whatsapp",
        val sim: Int? = null
    )

    /** A "which WhatsApp contact?" question waiting for a name or ordinal. */
    private data class PendingWhatsAppChoice(
        val matches: List<ContactsHelper.Match>,
        val action: String,
        val spoken: String
    )

    /** An AI app question waiting for "this conversation" or "new chat". */
    private data class PendingAiQuery(
        val query: String,
        val appName: String,
        val pkg: String,
        val label: String,
        val readAnswer: Boolean = false
    )

    /** A resolved outgoing call waiting for "yes". */
    private data class PendingDial(
        val number: String,
        val label: String,
        val sim: Int? = null
    )

    /** A dual-SIM picker is on screen and July is waiting for "SIM 1/2". */
    private data class PendingSimChoice(val label: String)

    /** A new Gmail draft waiting only for the subject/message content. */
    private data class PendingGmailCompose(
        val recipient: String,
        val subject: String = "",
        val message: String = ""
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

    /** Two or more launcher apps matched; the next words pick one. */
    private data class PendingAppChoice(val apps: List<PackageResolver.Launchable>)

    /** A bare "start a recording" waiting for Voice Recorder vs Camera. */
    private data class PendingRecorderSource(val originalCommand: String)

    /** A recording deletion waiting for an explicit "yes". */
    private data class PendingRecorderDelete(val targetName: String?, val deleteAll: Boolean)

    /** A calendar event deletion waiting for an explicit "yes". */
    private data class PendingCalendarDelete(val eventId: Long, val title: String)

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
        registerPhoneStateListener()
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
            ACTION_PILL_SINGLE_TAP -> {
                handlePillSingleTap()
                return START_NOT_STICKY
            }
            ACTION_PILL_DOUBLE_TAP -> {
                enterPillSleep()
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
        unregisterPhoneStateListener()
        isPausedForCall = false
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
        pendingDial = null
        pendingSim = null
        pendingGmailCompose = null
        pendingFormField = null
        pendingFormProfileAsk = false
        pendingDriveChoice = null
        pendingAppChoice = null
        pendingRecorderSource = null
        pendingRecorderDelete = null
        pendingCalendarDelete = null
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
        AssistantState.pillState.value = PillState.LIVE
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
        // PAUSED / SLEEP are sticky: internal activity changes must not repaint
        // the pill away from the user-controlled power state.
        when (AssistantState.pillState.value) {
            PillState.PAUSED -> AssistantState.activity.value = "paused"
            PillState.SLEEP -> AssistantState.activity.value = "sleep"
            PillState.LIVE -> AssistantState.activity.value = value
        }
    }

    // ------------------------------------------------------------------ pill state machine

    /** Cancels TTS/mic input without speaking and without changing pill state. */
    private fun stopOutputAndMic() {
        runCatching { tts.stop() }
        runCatching { VoiceOutput.stop() }
        runCatching { live?.interrupt() }
        isSpeaking = false
        onSpeechDone = null
        pttActive = false
        abandonAudioFocus()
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
    }

    private fun handlePillSingleTap() {
        when (PillGesture.stateAfterSingleTap(AssistantState.pillState.value)) {
            PillState.PAUSED -> pauseForPill()
            PillState.LIVE -> resumeLiveFromPill()
            PillState.SLEEP -> enterPillSleep()
        }
    }

    /** Single tap LIVE -> PAUSED: silent, stops speech and releases the mic. */
    private fun pauseForPill() {
        stopOutputAndMic()
        AssistantState.pillState.value = PillState.PAUSED
        AssistantState.activity.value = "paused"
        updateStatus("Paused")
    }

    /** Single tap PAUSED/SLEEP -> LIVE: resume listening immediately. */
    private fun resumeLiveFromPill() {
        if (!running || shuttingDown) return
        isPausedForCall = false
        isPausedForExternalRecorder = false
        cleanupRecorderHandoff()
        AssistantState.pillState.value = PillState.LIVE
        isAwake = true
        if (AppSettings.state.value.wakeWordRequired) scheduleSleep()
        if (!isReady) {
            AssistantState.activity.value = "idle"
            updateStatus(defaultIdleStatus())
            return
        }
        setActivity("listening")
        updateStatus(defaultIdleStatus())
        startListeningSource()
    }

    /** Double tap: SLEEP/Off until the user taps the pill again. */
    private fun enterPillSleep() {
        stopOutputAndMic()
        AssistantState.pillState.value = PillState.SLEEP
        AssistantState.activity.value = "sleep"
        updateStatus("Sleeping")
    }

    /**
     * Silent auto-pause for phone/WhatsApp calls and recorder/camera recording.
     * No confirmation is spoken and no timer auto-resumes: only a manual pill
     * tap returns July to LIVE.
     */
    private fun enterAutoPause(trigger: AutoPauseTrigger) {
        when (trigger) {
            AutoPauseTrigger.PHONE_CALL, AutoPauseTrigger.WHATSAPP_CALL -> {
                // WhatsApp calls also use the phone audio route; treat as call.
                if (trigger == AutoPauseTrigger.PHONE_CALL) isPausedForCall = true
            }
            AutoPauseTrigger.VOICE_RECORDER -> isPausedForExternalRecorder = true
            AutoPauseTrigger.CAMERA_RECORDING -> Unit
        }
        stopOutputAndMic()
        AssistantState.pillState.value = AutoPausePolicy.stateFor(trigger)
        AssistantState.activity.value = "paused"
        updateStatus("Paused")
        AuditLog.add("pause", "auto-paused for ${trigger.name.lowercase(Locale.US)}")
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
                pendingAction != null || pendingContact != null ||
                    pendingDial != null || pendingSim != null -> "confirm"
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
        // Never talk over a live phone call. The confirmation prompt has already
        // been spoken before the call is placed, so silently drop queued lines.
        if (isPausedForCall) {
            if (text.isNotBlank()) AuditLog.add("july", text)
            then?.invoke()
            return
        }
        // PAUSED and SLEEP are completely silent until the pill returns to LIVE.
        if (AssistantState.pillState.value != PillState.LIVE) {
            if (text.isNotBlank()) AuditLog.add("july", text)
            then?.invoke()
            return
        }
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
            // There is no bundled offline language model: the Brain is cloud-only
            // and the phone's SpeechRecognizer (or Whisper) handles input. Marking
            // ready here keeps local commands, TTS and accessibility working even
            // with no provider configured.
            modelReady = true
            main.post {
                if (!running) return@post
                isReady = true
                isAwake = !AppSettings.state.value.wakeWordRequired
                AssistantState.modelsReady.value = true
                AssistantState.error.value = if (Brain.hasProvider()) {
                    null
                } else {
                    "Cloud Brain is not configured. Add a provider key in Settings."
                }
                updateStatus(defaultIdleStatus())
                startListeningSource()
                speak("At your service, sir.")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error starting assistant", e)
            AssistantState.error.value = "Assistant error: ${e.message}"
            updateStatus("Assistant error")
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
     * Speech input priority: Gemini Live (when configured), the phone's own
     * recogniser, then Whisper over the network. There is no bundled offline
     * model, so when none of these is available July says so clearly instead of
     * pretending to listen.
     *
     * Whisper uses the same 16 kHz PCM capture path as the live stream.
     */
    private fun startListeningSource() {
        if (shouldUseLive()) {
            startLive()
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
        // The phone's recogniser is the primary fallback. Use it even when the
        // user turned it off, provided there is no network recogniser to use.
        if (available && (useSystem || !GroqStt.ready(this))) {
            speechUnavailableNotified = false
            setActivity("listening")
            startSystemListening()
            return
        }
        if (GroqStt.ready(this)) {
            speechUnavailableNotified = false
            Log.d(TAG, "Speech input: Groq whisper-large-v3-turbo")
            setActivity("listening")
            startCapture()
            return
        }
        noSpeechInput()
    }

    /**
     * Neither the phone recogniser nor a network recogniser can run. Say why
     * once, keep local commands and TTS alive, and stop pretending to listen.
     */
    private fun noSpeechInput() {
        systemAsrRunning = false
        capturing = false
        val message =
            "Speech input is unavailable, sir. Please check your connection or add a " +
                "speech key in Settings."
        AssistantState.error.value = message
        updateStatus("Speech input unavailable")
        if (!speechUnavailableNotified) {
            speechUnavailableNotified = true
            speak(message, force = true)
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
            fallbackFromSystemSpeech()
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
        isPausedForCall = false
        isPausedForExternalRecorder = false
        AssistantState.pillState.value = PillState.LIVE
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
                    fallbackFromSystemSpeech()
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
        if (AssistantState.pillState.value != PillState.LIVE) return true
        if (isPausedForExternalRecorder) return true
        // Never listen to (or talk over) a live phone call.
        if (isPausedForCall) return true
        if (!AppSettings.state.value.listenOnlyScreenOn) return false
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return !pm.isInteractive
    }

    /** True for the short window after a ring where call commands bypass guards. */
    private fun isCallListeningWindow(): Boolean =
        ringing || inCall || SystemClock.elapsedRealtime() < callListeningUntil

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
                    fallbackFromSystemSpeech()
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
                fallbackFromSystemSpeech()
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

    /** Android's speech service is missing or refused: try Whisper, else say so. */
    private fun fallbackFromSystemSpeech() {
        Log.w(TAG, "Phone recogniser unavailable; checking a network recogniser")
        systemAsrRunning = false
        runCatching {
            systemAsr?.cancel()
            systemAsr?.destroy()
        }
        systemAsr = null
        if (GroqStt.ready(this)) {
            AssistantState.error.value =
                "Phone speech service is unavailable. Using a network recogniser."
            main.postDelayed({
                if (running && isReady && !capturing) startCapture()
            }, 500)
            return
        }
        noSpeechInput()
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
            val groq = if (GroqStt.ready(this)) {
                GroqStt.transcribe(this, pcm, SAMPLE_RATE)
            } else {
                null
            }
            val text = groq?.trim().orEmpty()
            val engine = if (text.isNotEmpty()) "groq-whisper" else "none"
            main.post {
                busy.set(false)
                if (running && text.isNotEmpty()) {
                    handleVoiceInput(text, engine)
                } else if (running) {
                    // The network recogniser produced nothing. Fall back to the
                    // phone's built-in recogniser rather than a bundled model.
                    if (SpeechRecognizer.isRecognitionAvailable(this)) {
                        AssistantState.error.value =
                            "Network speech did not return text; using the phone's recogniser."
                        speechUnavailableNotified = false
                        systemAsrRunning = true
                        systemAsrFailures = 0
                        main.post { beginSystemListen() }
                    } else {
                        noSpeechInput()
                    }
                }
            }
        }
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

        // Batch 3 hard spoken refusals (Play Store install/update/buy, food
        // cart/checkout/pay/order, browser clear history/cache/data). Only
        // evaluated once July is addressed so wake-word gating is preserved.
        val addressed = !settings.wakeWordRequired || isAwake ||
            isPushToTalkBypass() || isCallListeningWindow() ||
            wakePattern().containsMatchIn(text)
        if (addressed) {
            BlockedRequests.check(text)?.let { blocked ->
                AuditLog.add("blocked", "${blocked.kind}: $text")
                DiagnosticLogger.action(
                    diag,
                    "blocked_request",
                    blocked.kind,
                    true,
                    "refused spoken request: ${text.take(120)}"
                )
                DiagnosticLogger.outcome(diag, "BLOCKED", blocked.kind)
                speak(blocked.speech, force = true) { afterCommand() }
                return
            }
        }

        // A resolved outgoing call waiting for "yes" / "call" / "confirm".
        val dial = pendingDial
        if (dial != null) {
            when {
                isNo(text) -> {
                    clearPendingDial()
                    speak("Very well, sir.", force = true) { afterCommand() }
                    return
                }
                isYes(text) || words(text).any { it == "call" || it == "dial" } -> {
                    clearPendingDial()
                    dialNumber(dial.number, dial.label, dial.sim)
                    afterCommand()
                    return
                }
                else -> {
                    clearPendingDial()
                    AuditLog.add("confirm", "changed mind")
                }
            }
        }

        // The OEM dual-SIM picker is waiting for "SIM 1" / "SIM 2".
        val simChoice = pendingSim
        if (simChoice != null) {
            val sim = parseSimChoice(text)
            if (sim != null) {
                clearPendingSim()
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        JulyAccessibilityService.instance?.chooseSimBlocking(sim) == true
                    }
                    speak(
                        if (ok) "Using SIM $sim, sir."
                        else "I couldn't choose SIM $sim, sir.",
                        force = true
                    ) { afterCommand() }
                }
                return
            }
            if (isNo(text)) {
                clearPendingSim()
                speak("Very well, sir.", force = true) { afterCommand() }
                return
            }
            clearPendingSim()
        }

        // A Gmail draft waiting for the topic/body it should contain.
        if (pendingGmailCompose != null) {
            handleGmailComposeReply(text)
            return
        }

        // An open "which contact?" question comes before everything else.
        if (pendingContact != null) {
            handleContactChoice(text)
            return
        }
        if (pendingWhatsAppChoice != null) {
            handleWhatsAppChoice(text)
            return
        }
        // Maps is waiting for "done"/"on" or a starting point.
        val maps = pendingMaps
        if (maps != null) {
            if (handleMapsFollowUp(maps, text)) return
            pendingMaps = null
        }
        val aiPending = pendingAiQuery
        if (aiPending != null) {
            handleAiConversationChoice(aiPending, text)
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
        val appChoice = pendingAppChoice
        if (appChoice != null) {
            handleAppChoice(appChoice, text)
            return
        }
        val recorderSource = pendingRecorderSource
        if (recorderSource != null) {
            handleRecorderSourceChoice(recorderSource, text)
            return
        }
        val recorderDelete = pendingRecorderDelete
        if (recorderDelete != null) {
            handleRecorderDeleteChoice(recorderDelete, text)
            return
        }
        val calendarDelete = pendingCalendarDelete
        if (calendarDelete != null) {
            handleCalendarDeleteChoice(calendarDelete, text)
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
        if (speakerMusicActive() && !isPlaybackCommand(text) && !isPushToTalkBypass() &&
            !isCallListeningWindow()
        ) {
            AuditLog.add("ignored", "speaker playback")
            updateStatus(defaultIdleStatus())
            return
        }

        // Wake-word gate.
        if (settings.wakeWordRequired && !isAwake && !isPushToTalkBypass() &&
            !isCallListeningWindow()
        ) {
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
        chainGmailTarget = steps.size > 1 && steps.any { GoogleAccountTarget.mentionsGmail(it) }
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
        // Batch 3 hard refusals: Play Store install/update/buy, food cart/
        // checkout/pay/order, and browser destructive data clearing are
        // refused aloud before any model or accessibility action can run.
        BlockedRequests.check(text)?.let { blocked ->
            AuditLog.add("blocked", "${blocked.kind}: $text")
            DiagnosticLogger.action(
                diag,
                "blocked_request",
                blocked.kind,
                true,
                "refused spoken request: ${text.take(120)}"
            )
            speak(blocked.speech, force = true) { afterCommand() }
            return
        }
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
        // Batch 3 local route (social, browser tabs/search, Play Store/food
        // search-only, Maps origin). Checked before generic app launching so
        // "open Instagram messages" routes to open_social_messages.
        Batch3CommandRouter.route(text)?.let { quick ->
            BrainState.lastProvider.value = "Local command"
            BrainState.lastModelId.value = "no model"
            AuditLog.add("ai", "batch3 local: ${quick.toString().take(200)}")
            val call = quick.optJSONArray("function_calls")?.optJSONObject(0)
            DiagnosticLogger.routeLocal(
                diag,
                call?.optString("name").orEmpty(),
                call?.optJSONObject("arguments")
            )
            handleResponse(quick.toString())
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
            // No key, cloud off, or every provider refused. There is no bundled
            // on-device brain, so explain clearly and keep local commands alive.
            val message = when {
                !AppSettings.state.value.cloudEnabled ->
                    "Cloud Brain is turned off, sir. Please enable it or add an API key in Settings."
                !Brain.hasProvider() ->
                    "Cloud Brain is not configured, sir. Please add a provider key in Settings."
                else ->
                    "Cloud Brain is offline or refused the request, sir. Please check your " +
                        "connection or API key in Settings."
            }
            AssistantState.error.value = message
            BrainState.lastProvider.value = "Cloud Brain unavailable"
            BrainState.lastModelId.value = "no model"
            AuditLog.add("ai", "brain unavailable")
            DiagnosticLogger.routeOnDevice(diag, "", null)
            speak(message, force = true) { afterCommand() }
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
        clearPendingAppChoice()
        clearPendingRecorderSource()
        clearPendingRecorderDelete()
        clearPendingCalendarDelete()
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
        clearPendingAppChoice()
        clearPendingRecorderSource()
        clearPendingRecorderDelete()
        clearPendingCalendarDelete()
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

        if (isDeviceLocked() &&
            name !in setOf("answer_call", "decline_call", "silence_call")
        ) {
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
            "call_contact" -> if (settings.allowCalls) Decision(Risk.AUTO, "")
            else Decision(Risk.BLOCK, "Calls are turned off in settings.")
            "answer_call", "decline_call" -> if (settings.allowCalls) Decision(Risk.AUTO, "")
            else Decision(Risk.BLOCK, "Calls are turned off in settings.")
            "set_alarm", "set_timer" -> Decision(Risk.AUTO, "")
            "delete_timer" -> Decision(Risk.AUTO, "")
            "media_control", "play_music" -> Decision(Risk.AUTO, "")
            "clear_recent_apps", "control_voice_recorder", "switch_google_account",
            "scroll_up", "download_image", "dismiss_timer", "delete_alarm" ->
                Decision(Risk.AUTO, "")
            "gmail_unread_summary", "gmail_sender_summary",
            "gmail_draft_reply", "gmail_compose_draft" -> Decision(Risk.AUTO, "")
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
            "create_calendar_event", "navigate_to", "system_control", "calendar_action",
            "search_in_app", "open_social_messages" -> Decision(Risk.AUTO, "")
            "browser_tab" -> {
                val action = clean(args.optString("action")).lowercase(Locale.US)
                if (action in setOf("new", "switch", "next", "previous", "close")) {
                    Decision(Risk.AUTO, "")
                } else {
                    Decision(Risk.BLOCK, "That browser tab action is not supported.")
                }
            }
            else -> Decision(spec.baseRisk, "")
        }
        if (decision.risk.ordinal < spec.baseRisk.ordinal &&
            name !in MESSAGE_TOOLS && name != "call_contact"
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
                "whatsapp_action" -> {
                    val action = clean(args.optString("action")).lowercase(Locale.US)
                    val contact = clean(args.optString("contact"))
                    when (action) {
                        "voice_call" -> "voice call $contact on WhatsApp"
                        "video_call" -> "video call $contact on WhatsApp"
                        else -> "open the WhatsApp chat with $contact"
                    }
                }
                "camera_control" -> {
                    when (clean(args.optString("action")).lowercase(Locale.US)) {
                        "record_front" -> "record a video with the front camera"
                        "record_back" -> "record a video"
                        else -> "open the camera"
                    }
                }
                "youtube_channel" ->
                    "open ${clean(args.optString("channel"))} on YouTube"
                "call_contact" -> "call ${clean(args.optString("name_or_number"))}"
                "answer_call" -> "answer the call"
                "decline_call" -> "decline the call"
                "silence_call" -> "silence the ringtone"
                "gmail_unread_summary" -> "summarise your unread mail"
                "gmail_sender_summary" ->
                    "summarise mail from ${clean(args.optString("sender_name"))}"
                "gmail_draft_reply" ->
                    "draft a reply to ${clean(args.optString("target_hint"))}"
                "gmail_compose_draft" ->
                    "draft a mail to ${clean(args.optString("recipient"))}"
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
                        .lowercase(Locale.US)
                    when (action) {
                        "set_password" -> "change the hotspot password"
                        "set_limit", "set_max", "set_connections" ->
                            "limit the hotspot to ${args.optInt("max_connections")} devices"
                        "open", "configure", "status", "toggle" ->
                            "open the hotspot settings"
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
                "open_social_messages" -> {
                    val app = clean(args.optString("app_name"))
                    val query = clean(args.optString("query"))
                    if (query.isBlank()) "open $app messages"
                    else "open $app messages for $query"
                }
                "browser_tab" -> {
                    val action = clean(args.optString("action"))
                    val target = clean(args.optString("target"))
                    when {
                        target.isNotBlank() && action == "switch" -> "switch to the $target tab"
                        action == "new" -> "open a new browser tab"
                        action == "close" -> "close the current browser tab"
                        action == "next" -> "switch to the next browser tab"
                        action == "previous" -> "switch to the previous browser tab"
                        else -> "switch browser tab"
                    }
                }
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
                "delete_timer" -> {
                    val deleteAll = args.optBoolean("delete_all", false)
                    val seconds = if (args.has("seconds")) {
                        args.optInt("seconds")
                    } else {
                        TimerDeleteRequest.durationSeconds(clean(args.optString("duration_text"))) ?: 0
                    }
                    if (deleteAll || seconds <= 0) "delete all timers"
                    else "delete the ${spokenDuration(seconds)} timer"
                }
                "calendar_action" -> {
                    val action = clean(args.optString("action")).lowercase(Locale.US)
                    val title = clean(args.optString("title"))
                    val date = clean(args.optString("date_text"))
                    val time = clean(args.optString("time_text"))
                    val whenPart = listOf(date, time).filter { it.isNotBlank() }
                        .joinToString(" at ")
                    when (action) {
                        "delete", "remove", "cancel", "erase", "trash" ->
                            "delete the $title event" + (if (whenPart.isBlank()) "" else " on $whenPart")
                        "modify", "change", "move", "reschedule", "update", "rename", "edit" -> {
                            val newTitle = clean(args.optString("new_title"))
                            val newTime = clean(args.optString("new_time"))
                            val change = when {
                                newTitle.isNotBlank() -> "rename it to $newTitle"
                                newTime.isNotBlank() -> "move it to $newTime"
                                whenPart.isNotBlank() -> "change it to $whenPart"
                                else -> "modify it"
                            }
                            "change the $title event and $change"
                        }
                        else -> "add $title to your calendar" +
                            (if (whenPart.isBlank()) "" else " for $whenPart")
                    }
                }
                "control_voice_recorder" -> when (clean(args.optString("action")).lowercase()) {
                    "choose_source" -> "choose between the voice recorder and the camera"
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
                    "switch ${if (GoogleAccountTarget.explicitTarget(args.optString("target_app")) == GoogleAccountTarget.GMAIL) "Gmail" else "Google Drive"} to ${clean(args.optString("account_hint"))}"
                "drive_search_and_share" -> {
                    val q = clean(args.optString("query"))
                    val contact = clean(args.optString("whatsapp_contact"))
                    if (args.optBoolean("make_public", false)) {
                        "make ${if (q.isBlank()) "this file" else "\"$q\""} viewable by anyone with the link" +
                            (if (contact.isBlank()) "" else " and share it with $contact")
                    } else {
                        "ask how to share ${if (q.isBlank()) "the open file" else "\"$q\""} in Google Drive"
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
        chainGmailTarget = false
        // Rolling memory only lives while a task is open. An ask_user question
        // keeps it for exactly one more turn; everything else is dropped here.
        if (awaitingDetail) {
            awaitingDetail = false
        } else {
            Brain.clearHistory()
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
            dialNumber(chosen.number, chosen.name, pending.sim)
            afterCommand()
        }
    }

    private fun askContactChoice(
        matches: List<ContactsHelper.Match>,
        message: String = "",
        channel: String = "whatsapp",
        query: String = "",
        sim: Int? = null
    ): Boolean {
        val options = matches.take(MAX_CONTACT_CHOICES)
        val pending = PendingContact(options, message, channel, sim)
        pendingContact = pending
        startContactChoiceTimeout()
        setActivity("confirm")
        val names = options.joinToString(", ") { it.name }
        val prompt = when {
            message.isNotEmpty() && channel == "sms" -> "I found $names. Who should I text?"
            message.isNotEmpty() -> "I found $names. Who should I message?"
            query.isNotBlank() ->
                "I couldn't find $query, sir, but I found $names. Which one should I call?"
            else -> "I found $names. Which one should I call?"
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
        val index = OrdinalChoice.index(spoken)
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
        pendingWhatsAppChoice = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    private fun startPendingDialTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingDial != null) {
                clearPendingDial()
                speak("Very well, sir.", force = true) { afterCommand() }
            }
        }
    }

    private fun clearPendingDial() {
        pendingDial = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    private fun startPendingSimTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(SIM_CHOICE_TIMEOUT_MS)
            if (pendingSim != null) {
                clearPendingSim()
                speak("Leaving the SIM choice to the phone, sir.", force = true) {
                    afterCommand()
                }
            }
        }
    }

    private fun clearPendingSim() {
        pendingSim = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    /** "SIM 1", "sim two", "first sim", "second one" -> 1/2, otherwise null. */
    private fun parseSimChoice(text: String): Int? {
        val spoken = words(text.lowercase(Locale.US)).toSet()
        val mentionsSim = spoken.any { it == "sim" || it == "sim1" || it == "sim2" }
        val first = spoken.any { it == "1" || it == "one" || it == "first" }
        val second = spoken.any { it == "2" || it == "two" || it == "second" }
        if (!mentionsSim && !first && !second) return null
        return when {
            first && !second -> 1
            second && !first -> 2
            else -> null
        }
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

    // ------------------------------------------------------------ app name choice

    private fun handleAppChoice(pending: PendingAppChoice, text: String) {
        if (isNo(text)) {
            clearPendingAppChoice()
            speak("Very well, sir.") { afterCommand() }
            return
        }
        val chosen = PackageResolver.matching(text, pending.apps).firstOrNull()
            ?: ordinalApp(pending.apps, text)
        if (chosen == null) {
            val names = pending.apps.joinToString(" or ") { it.label }
            speak("Which one, sir: $names?", force = true)
            return
        }
        clearPendingAppChoice()
        openResolvedApp(chosen)
        afterCommand()
    }

    private fun ordinalApp(
        apps: List<PackageResolver.Launchable>,
        text: String
    ): PackageResolver.Launchable? {
        val spoken = words(text.lowercase(Locale.US)).toSet()
        val index = when {
            spoken.any { it == "first" || it == "1" || it == "one" } -> 0
            spoken.any { it == "second" || it == "2" || it == "two" } -> 1
            spoken.any { it == "third" || it == "3" || it == "three" } -> 2
            spoken.any { it == "fourth" || it == "4" || it == "four" } -> 3
            else -> -1
        }
        return apps.getOrNull(index)
    }

    private fun startAppChoiceTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingAppChoice != null) {
                clearPendingAppChoice()
                speak("Very well, sir.") { afterCommand() }
            }
        }
    }

    private fun clearPendingAppChoice() {
        pendingAppChoice = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    // -------------------------------------------------------- recorder source/delete

    private fun handleRecorderSourceChoice(pending: PendingRecorderSource, text: String) {
        val lower = text.lowercase(Locale.US)
        val wantsCamera = Regex("\\b(?:camera|video|photo|camcorder|film)\\b").containsMatchIn(lower)
        val wantsVoice = Regex("\\b(?:voice|audio|sound|recorder|record|memo|note)\\b")
            .containsMatchIn(lower)
        clearPendingRecorderSource()
        when {
            wantsCamera -> {
                scope.launch {
                    openApp(JSONObject().put("app_name", "Camera"))
                    afterCommand()
                }
            }
            wantsVoice -> {
                scope.launch {
                    controlVoiceRecorder(JSONObject().put("action", "start"))
                    afterCommand()
                }
            }
            else -> processVoiceCommand(text)
        }
    }

    private fun startRecorderSourceTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingRecorderSource != null) {
                clearPendingRecorderSource()
                speak("Very well, sir.") { afterCommand() }
            }
        }
    }

    private fun clearPendingRecorderSource() {
        pendingRecorderSource = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    private fun handleRecorderDeleteChoice(pending: PendingRecorderDelete, text: String) {
        if (isNo(text)) {
            clearPendingRecorderDelete()
            speak("Very well, sir. I left the recording untouched.") { afterCommand() }
            return
        }
        if (!isYes(text)) {
            clearPendingRecorderDelete()
            processVoiceCommand(text)
            return
        }
        clearPendingRecorderDelete()
        val args = JSONObject()
            .put("action", if (pending.deleteAll) "delete_all" else "delete")
            .put("confirmed", true)
        pending.targetName?.let { args.put("target_name", it) }
        scope.launch {
            controlVoiceRecorder(args)
            afterCommand()
        }
    }

    private fun startRecorderDeleteTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingRecorderDelete != null) {
                clearPendingRecorderDelete()
                speak("Very well, sir. I left the recording untouched.") { afterCommand() }
            }
        }
    }

    private fun clearPendingRecorderDelete() {
        pendingRecorderDelete = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    // ------------------------------------------------------- calendar delete choice

    private fun handleCalendarDeleteChoice(pending: PendingCalendarDelete, text: String) {
        if (isNo(text)) {
            clearPendingCalendarDelete()
            speak("Very well, sir. I kept the event.") { afterCommand() }
            return
        }
        if (!isYes(text)) {
            clearPendingCalendarDelete()
            processVoiceCommand(text)
            return
        }
        clearPendingCalendarDelete()
        val removed = runCatching {
            contentResolver.delete(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, pending.eventId),
                null,
                null
            )
        }.getOrDefault(0)
        if (removed > 0) {
            speak("Deleted ${pending.title} from your calendar, sir.", force = true) { afterCommand() }
        } else {
            speak("I couldn't delete ${pending.title}, sir.", force = true) { afterCommand() }
        }
    }

    private fun startCalendarDeleteTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(CONFIRM_TIMEOUT_MS)
            if (pendingCalendarDelete != null) {
                clearPendingCalendarDelete()
                speak("Very well, sir. I kept the event.") { afterCommand() }
            }
        }
    }

    private fun clearPendingCalendarDelete() {
        pendingCalendarDelete = null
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
            "whatsapp_action" -> whatsAppAction(args)
            "camera_control" -> cameraControl(args)
            "youtube_channel" -> openYouTubeChannel(args)
            "send_message" -> sendMessage(args)
            "open_url" -> openUrl(args)
            "read_form" -> readForm()
            "fill_form" -> fillForm(args)
            "submit_form" -> submitForm()
            "call_contact" -> callContact(args)
            "answer_call" -> answerCall(true, args)
            "decline_call" -> answerCall(false, args)
            "silence_call" -> silenceCall()
            "gmail_unread_summary" -> gmailUnreadSummary(args)
            "gmail_sender_summary" -> gmailSenderSummary(args)
            "gmail_draft_reply" -> gmailDraftReply(args)
            "gmail_compose_draft" -> gmailComposeDraft(args)
            "web_search" -> searchWeb(args)
            "youtube_search" -> searchYouTube(args)
            "set_alarm" -> setAlarm(args)
            "set_timer" -> setTimer(args)
            "delete_timer" -> deleteTimer(args)
            "media_control" -> controlMedia(args)
            "set_volume" -> setVolume(args)
            "read_notifications" -> readNotifications(args)
            "send_sms" -> sendSms(args)
            "read_sms" -> readSms(args)
            "create_calendar_event" -> createCalendarEvent(args)
            "calendar_action" -> calendarAction(args)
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
            "open_social_messages" -> openSocialMessages(args)
            "browser_tab" -> browserTab(args)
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
        val spokenArg = clean(args.optString("app_name"))
        // Bare "open a new chat and search X" targets the active AI app,
        // defaulting to Gemini when July or a non-AI app is foreground.
        val spoken = if (args.optBoolean("foreground_ai", false)) {
            when (JulyAccessibilityService.instance?.currentPackage()) {
                "com.openai.chatgpt" -> "ChatGPT"
                "com.anthropic.claude" -> "Claude"
                "com.perplexity.ai" -> "Perplexity"
                "com.microsoft.copilot" -> "Copilot"
                else -> "Gemini"
            }
        } else {
            spokenArg
        }
        var query = clean(args.optString("query"))
        if (spoken.isEmpty() || query.isEmpty()) return false
        val resolved = resolveApp(spoken) ?: run {
            speak("I'm afraid I couldn't find $spoken, sir.")
            return false
        }
        val (pkg, label) = resolved
        val isAi = pkg in AI_APP_PACKAGES
        if (PlayStoreAssistant.isPlayStorePackage(pkg) && PlayStoreAssistant.isForbiddenRequest(query)) {
            DiagnosticLogger.action(
                diag, "play_store_guard", query, false, "search-only refusal in search_in_app"
            )
            speak(PlayStoreAssistant.refusalSpeech(), force = true)
            return false
        }
        if (FoodOrderingAssistant.isFoodPackage(pkg) && FoodOrderingAssistant.isForbiddenRequest(query)) {
            DiagnosticLogger.action(
                diag, "food_guard", query, false, "search-only refusal in search_in_app"
            )
            speak(FoodOrderingAssistant.refusalSpeech(), force = true)
            return false
        }
        val readAnswer = args.optBoolean("read_answer", false)
        val explicitNewChat = args.optBoolean("new_chat", false)
        var newChat = AiAppCommand.newChatRequested(explicitNewChat, query)
        if (isAi) {
            query = query.replace(
                Regex("\\b(?:in\\s+a\\s+|start\\s+a\\s+|open\\s+a\\s+)?(?:new|fresh|another)\\s+chat\\b",
                    RegexOption.IGNORE_CASE),
                ""
            ).trim(' ', ',', '.')
            DiagnosticLogger.action(
                diag,
                "ai_new_chat",
                label,
                newChat,
                if (newChat) "requested (explicit=$explicitNewChat)"
                else "skipped: continuing active chat"
            )
            if (query.isEmpty()) return false
        }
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
        if (isAi) {
            svc.aiForegroundPackages(label).forEach { svc.allowPackage(it) }
        }
        openedThisCommand = true
        lastOpenedPkg = pkg
        if (!isAi) {
            if (SocialAppAssistant.isSocialPackage(pkg)) {
                DiagnosticLogger.action(diag, "social_open", label, true, "pkg=$pkg")
            }
            val ok = withContext(Dispatchers.IO) {
                if (!svc.waitForPackage(pkg, 10_000)) return@withContext false
                svc.waitForScreenSettle(4_000)
                when {
                    SocialAppAssistant.isSocialPackage(pkg) ->
                        svc.searchInSocialAppBlocking(label, query)
                    PlayStoreAssistant.isPlayStorePackage(pkg) ->
                        svc.searchPlayStoreBlocking(query)
                    FoodOrderingAssistant.isFoodPackage(pkg) ->
                        svc.searchFoodAppBlocking(label, query)
                    BrowserAssistant.isBrowserAppPackage(pkg) ->
                        svc.searchInBrowserAppBlocking(label, query)
                    else -> svc.searchInAppBlocking(query)
                }
            }
            DiagnosticLogger.action(
                diag,
                "search_in_app",
                "$label: $query",
                ok,
                "pkg=$pkg"
            )
            if (ok) speak("Searching $query on $label, sir.")
            else speak("I couldn't find the search box in $label, sir.", force = true)
            return ok
        }

        val aiPackages = svc.aiForegroundPackages(label).ifEmpty { setOf(pkg) }
        val result = withContext(Dispatchers.IO) {
            if (!svc.waitForPackageAny(aiPackages.toList(), 10_000)) {
                return@withContext JulyAccessibilityService.AiAskResult.FAILED
            }
            svc.waitForScreenSettle(3_000)
            svc.aiAskBlocking(label, query, newChat)
        }
        return when (result) {
            JulyAccessibilityService.AiAskResult.ASKED -> {
                if (readAnswer) {
                    speak("Asked $label, sir. I'll read the answer when it appears.")
                } else {
                    speak(aiSubmittedSpeech(label))
                }
                true
            }
            JulyAccessibilityService.AiAskResult.NEED_CONVERSATION_CHOICE -> {
                pendingAiQuery = PendingAiQuery(
                    query, spoken, pkg, label, readAnswer = readAnswer
                )
                setActivity("confirm")
                speak("Should I ask in this conversation or start a new chat, sir?", force = true)
                false
            }
            JulyAccessibilityService.AiAskResult.FAILED -> {
                speak("I couldn't send your question in $label, sir.", force = true)
                false
            }
        }
    }

    /** Opens Instagram/Facebook messages/chats/DMs or Messenger's inbox. */
    private suspend fun openSocialMessages(args: JSONObject): Boolean {
        val spoken = clean(args.optString("app_name"))
        val query = clean(args.optString("query"))
        if (spoken.isEmpty()) return false
        val app = SocialAppAssistant.canonicalApp(spoken) ?: spoken
        val resolved = resolveApp(app) ?: run {
            speak("I'm afraid I couldn't find $app, sir.")
            return false
        }
        val (pkg, label) = resolved
        val decision = ActionPolicy.classifyOpenApp(label, pkg)
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        val alreadyOpen = JulyAccessibilityService.instance?.currentPackage() == pkg
        if (!alreadyOpen) {
            if (!launchPackage(pkg)) {
                speak("I'm afraid I couldn't open $label, sir.")
                return false
            }
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        DiagnosticLogger.action(
            diag,
            "social_open",
            label,
            true,
            "messages flow pkg=$pkg query=${query.take(80)}"
        )
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(pkg, 10_000)) return@withContext false
            svc.waitForScreenSettle(3_500)
            svc.openSocialMessagesBlocking(label, query.ifBlank { null })
        }
        if (ok) {
            if (query.isNotBlank()) speak("Searching $query in $label messages, sir.")
            else speak("Opening $label messages, sir.")
        } else {
            speak("I couldn't open messages in $label, sir.", force = true)
        }
        return ok
    }

    /** Chrome/Google tab actions: new, switch, next, previous, close. */
    private suspend fun browserTab(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).lowercase(Locale.US)
        if (action !in setOf("new", "switch", "next", "previous", "close")) return false
        val spokenApp = clean(args.optString("app_name"))
        val target = clean(args.optString("target"))
        val index = args.optInt("index", 0)
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val foreground = svc.currentPackage()
        val explicitApp = BrowserAssistant.canonicalApp(spokenApp)
        val activeBrowser = when (foreground) {
            BrowserAssistant.CHROME -> "Chrome"
            BrowserAssistant.GOOGLE -> "Google"
            else -> null
        }
        val appName = explicitApp ?: activeBrowser
        if (appName == null && action != "new") {
            speak("Please open Chrome or Google first, sir.", force = true)
            return false
        }
        val wantedName = appName ?: "Chrome"
        val wantedPkg = when (wantedName) {
            "Chrome" -> BrowserAssistant.CHROME
            else -> BrowserAssistant.GOOGLE
        }
        if (foreground != wantedPkg) {
            if (!launchPackage(wantedPkg)) {
                speak("I'm afraid I couldn't open $wantedName, sir.", force = true)
                return false
            }
            svc.allowPackage(wantedPkg)
            openedThisCommand = true
            lastOpenedPkg = wantedPkg
            withContext(Dispatchers.IO) {
                svc.waitForPackage(wantedPkg, 10_000)
                svc.waitForScreenSettle(3_000)
            }
        }
        DiagnosticLogger.action(
            diag,
            "browser_tab_request",
            listOf(wantedName, action, target, index.toString())
                .filter { it.isNotBlank() && it != "0" }
                .joinToString(" "),
            true,
            "foreground=$foreground"
        )
        val ok = withContext(Dispatchers.IO) {
            svc.browserTabBlocking(action, target, index)
        }
        val speech = when {
            ok && action == "new" -> "Opened a new tab, sir."
            ok && action == "close" -> "Closed the tab, sir."
            ok && action == "switch" && target.isNotBlank() ->
                "Switched to the $target tab, sir."
            ok -> "Switched tabs, sir."
            action == "new" -> "I couldn't open a new tab, sir."
            action == "close" -> "I couldn't close the tab, sir."
            else -> "I couldn't switch tabs, sir."
        }
        speak(speech, force = !ok)
        return ok
    }

    /** Neutral confirmation after submitting; Gemini uses its natural wording. */
    private fun aiSubmittedSpeech(label: String): String {
        val lower = label.lowercase(Locale.US)
        return if (lower.contains("gemini") || lower.contains("bard")) {
            "Sent to Gemini, sir."
        } else {
            "Asked $label, sir."
        }
    }

    /** Handles the "this conversation or new chat" answer for an AI app. */
    private fun handleAiConversationChoice(pending: PendingAiQuery, text: String) {
        pendingAiQuery = null
        val lower = text.lowercase(Locale.US)
        val newChat = lower.contains("new") || lower.contains("fresh") ||
            lower.contains("another")
        val existing = lower.contains("this") || lower.contains("existing") ||
            lower.contains("current") || lower.contains("continue")
        if (!newChat && !existing && !isYes(text)) {
            // Unclear answer: ask again once.
            pendingAiQuery = pending
            speak("Should I ask in this conversation or start a new chat, sir?", force = true)
            return
        }
        val svc = JulyAccessibilityService.instance ?: return
        scope.launch {
            val aiPackages = svc.aiForegroundPackages(pending.label)
                .ifEmpty { setOf(pending.pkg) }
            val result = withContext(Dispatchers.IO) {
                if (!svc.waitForPackageAny(aiPackages.toList(), 6_000)) {
                    return@withContext JulyAccessibilityService.AiAskResult.FAILED
                }
                svc.aiAskBlocking(pending.label, pending.query, newChat)
            }
            when (result) {
                JulyAccessibilityService.AiAskResult.ASKED -> {
                    if (pending.readAnswer) {
                        speak("Asked ${pending.label}, sir. I'll read the answer when it appears.")
                    } else {
                        speak(aiSubmittedSpeech(pending.label))
                    }
                }
                JulyAccessibilityService.AiAskResult.NEED_CONVERSATION_CHOICE ->
                    speak("Should I ask in this conversation or start a new chat, sir?", force = true)
                JulyAccessibilityService.AiAskResult.FAILED ->
                    speak("I couldn't send your question in ${pending.label}, sir.", force = true)
            }
            afterCommand()
        }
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

    /** Deletes all Clock timers, or only the one matching a spoken duration. */
    private suspend fun deleteTimer(args: JSONObject): Boolean {
        val deleteAll = args.optBoolean("delete_all", false)
        val seconds = when {
            args.has("seconds") -> args.optInt("seconds")
            clean(args.optString("duration_text")).isNotBlank() ->
                TimerDeleteRequest.durationSeconds(clean(args.optString("duration_text")))
            else -> null
        }
        if (!deleteAll && (seconds == null || seconds <= 0)) {
            speak("Which timer should I delete, sir?", force = true)
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        if (!startClockIntent(Intent(AlarmClock.ACTION_SHOW_TIMERS))) {
            speak("I couldn't open the timer list, sir.", force = true)
            return false
        }
        val removed = withContext(Dispatchers.IO) {
            if (!svc.waitForScreenSettle(2_000)) return@withContext 0
            Thread.sleep(700)
            svc.deleteTimersBlocking(seconds, deleteAll)
        }
        return when {
            removed <= 0 -> {
                speak(
                    if (deleteAll) "I couldn't find any timers to delete, sir."
                    else "I couldn't find a ${spokenDuration(seconds ?: 0)} timer, sir.",
                    force = true
                )
                false
            }
            deleteAll -> {
                speak(
                    "Deleted $removed timer${if (removed == 1) "" else "s"}, sir.",
                    force = true
                )
                true
            }
            else -> {
                speak("Deleted the ${spokenDuration(seconds ?: 0)} timer, sir.", force = true)
                true
            }
        }
    }

    private fun spokenDuration(seconds: Int): String {
        if (seconds <= 0) return "timer"
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        val parts = mutableListOf<String>()
        if (hours > 0) parts += "$hours hour${if (hours == 1) "" else "s"}"
        if (minutes > 0) parts += "$minutes minute${if (minutes == 1) "" else "s"}"
        if (secs > 0 || parts.isEmpty()) parts += "$secs second${if (secs == 1) "" else "s"}"
        return parts.joinToString(" ")
    }

    // ------------------------------------------------------------------ voice recorder

    private suspend fun controlVoiceRecorder(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).ifBlank { "start" }.lowercase()
        if (action == "choose_source") {
            pendingRecorderSource = PendingRecorderSource("recording")
            startRecorderSourceTimeout()
            setActivity("confirm")
            speak("Should I open Camera or Voice Recorder, sir?", force = true)
            return true
        }
        if (action == "stop") return stopExternalRecorder()
        val confirmed = args.optBoolean("confirmed", false)
        val requestedTarget = clean(args.optString("target_name"))
        if (!confirmed && action == "delete_all") {
            pendingRecorderDelete = PendingRecorderDelete(targetName = null, deleteAll = true)
            startRecorderDeleteTimeout()
            setActivity("confirm")
            speak("Shall I delete every recording, sir? This cannot be undone.", force = true)
            return true
        }
        if (!confirmed && action == "delete") {
            if (requestedTarget.isBlank()) {
                speak("I'm not sure which recording you mean, sir.", force = true)
                return false
            }
            pendingRecorderDelete = PendingRecorderDelete(
                targetName = requestedTarget,
                deleteAll = false
            )
            startRecorderDeleteTimeout()
            setActivity("confirm")
            speak("Shall I delete the recording \"$requestedTarget\", sir?", force = true)
            return true
        }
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

    /** Releases July's microphone and auto-pauses silently for the recorder. */
    private fun pauseMicForRecorder() {
        if (isPausedForExternalRecorder && AssistantState.pillState.value == PillState.PAUSED) return
        isPausedForExternalRecorder = true
        stopOutputAndMic()
        AssistantState.pillState.value = AutoPausePolicy.stateFor(AutoPauseTrigger.VOICE_RECORDER)
        AssistantState.activity.value = "paused"
        updateStatus("Paused")
        AuditLog.add("pause", "auto-paused for voice recorder")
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

    private fun cleanupRecorderHandoff() {
        recorderWatchJob?.cancel()
        recorderWatchJob = null
        unregisterRecorderCallback()
        JulyAccessibilityService.onForegroundPackage = null
        recorderPackage = null
        recorderForegroundSeen = false
    }

    /**
     * Cleans up after the external recording ends. Deliberately does NOT resume
     * listening or speak: July stays PAUSED until the user taps the pill.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun finishRecorderHandoff(reason: String, announce: Boolean = true) {
        if (!isPausedForExternalRecorder) return
        isPausedForExternalRecorder = false
        cleanupRecorderHandoff()
        AuditLog.add("recorder", reason)
        if (!running) return
        if (AssistantState.pillState.value == PillState.PAUSED) {
            AssistantState.activity.value = "paused"
            updateStatus("Paused")
        }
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
        // Recent/latest/newest video from a channel is YouTube's channel flow,
        // even if the model picked play_music or STT dropped "YouTube".
        if (!playlistMode && Regex(
                "\\b(?:recent|latest|newest)\\s+videos?\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(query)
        ) {
            val channel = YouTubeChannelCommand.parseRecent("play $query")
            if (channel != null) {
                return openYouTubeChannel(
                    JSONObject().put("channel", channel).put("recent", true)
                )
            }
            speak("I couldn't tell which channel's recent video you want, sir.", force = true)
            return false
        }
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
        val visible = PlaylistPrompt.candidates(candidates)
        pendingPlaylist = PendingPlaylist(visible, label, pkg)
        setActivity("confirm")
        speak(PlaylistPrompt.sentence(visible), force = true)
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

    // ------------------------------------------------------------------ Gmail

    private suspend fun openGmailForAutomation(): JulyAccessibilityService? {
        val pkg = GMAIL_PACKAGE
        if (packageManager.getLaunchIntentForPackage(pkg) == null) {
            speak("Gmail isn't installed, sir.")
            return null
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return null
        }
        if (svc.currentPackage() != pkg) {
            if (!launchPackage(pkg)) {
                speak("I couldn't open Gmail, sir.")
                return null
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
        return svc
    }

    /** Fetches the unread list, filters private mail and fills the cache. */
    private suspend fun refreshGmailUnread(
        svc: JulyAccessibilityService,
        accountHint: String = "",
        existing: List<GmailSessionCache.Item> = emptyList()
    ): Int {
        val rows = withContext(Dispatchers.IO) {
            if (accountHint.isNotBlank()) svc.gmailSwitchAccountBlocking(accountHint)
            svc.gmailSearchBlocking("is:unread")
            svc.gmailCollectUnreadBlocking(100, 15)
        }
        val sensitive = rows.count {
            GmailPrivacy.isSensitive(it.sender, it.subject, it.snippet)
        }
        val safe = rows
            .filterNot { GmailPrivacy.isSensitive(it.sender, it.subject, it.snippet) }
            .map { GmailSessionCache.Item(0, it.sender, it.subject, it.snippet) }
        val merged = (existing + safe)
        GmailSessionCache.save(merged, GmailSessionCache.skippedCount() + sensitive)
        return safe.size
    }

    private fun joinNatural(parts: List<String>): String = when (parts.size) {
        0 -> ""
        1 -> parts[0]
        2 -> "${parts[0]} and ${parts[1]}"
        else -> parts.dropLast(1).joinToString(", ") + ", and " + parts.last()
    }

    private fun unreadSentence(skipped: Int): String {
        val items = GmailSessionCache.all()
        if (items.isEmpty()) {
            val privateNote = if (skipped > 0) {
                " Plus $skipped bank or security ${if (skipped == 1) "alert" else "alerts"} kept private."
            } else ""
            return "There is no readable unread mail, sir.$privateNote"
        }
        val groups = GmailSessionCache.groupCounts().take(6).map { (sender, count) ->
            if (count == 1) "1 from $sender" else "$count from $sender"
        }
        var sentence = "You have ${items.size} unread " +
            (if (items.size == 1) "email" else "emails") +
            ", sir: ${joinNatural(groups)}."
        if (skipped > 0) {
            sentence += " Plus $skipped bank or security " +
                (if (skipped == 1) "alert" else "alerts") + " kept private."
        }
        return sentence
    }

    private suspend fun gmailUnreadSummary(args: JSONObject): Boolean {
        val account = clean(args.optString("account_hint"))
        val svc = openGmailForAutomation() ?: return false
        GmailSessionCache.clear()
        val safeCount = refreshGmailUnread(svc, account)
        val skipped = GmailSessionCache.skippedCount()
        if (safeCount == 0 && skipped == 0) {
            speak("I couldn't see any unread mail in Gmail, sir.", force = true)
            return false
        }
        speak(unreadSentence(skipped), force = true)
        return true
    }

    private fun oneLine(text: String, limit: Int = 150): String {
        var s = text.replace(Regex("\\s+"), " ").trim()
        if (s.length > limit) {
            val cut = s.lastIndexOf(' ', limit)
            s = if (cut > 40) s.substring(0, cut) else s.take(limit)
            s = s.trimEnd(',', ';', ':', ' ') + "…"
        }
        return s
    }

    private fun ordinalWord(n: Int): String = when (n) {
        1 -> "1st"; 2 -> "2nd"; 3 -> "3rd"; else -> "${n}th"
    }

    private suspend fun gmailSenderSummary(args: JSONObject): Boolean {
        val sender = clean(args.optString("sender_name"))
        if (sender.isBlank()) {
            speak("Which sender should I summarise, sir?")
            return false
        }
        val account = clean(args.optString("account_hint"))
        // The cache lives for ten minutes, so a follow-up 20–30 seconds later
        // still resolves without another scan or another app launch.
        var items = GmailSessionCache.resolveAll(sender)
        if (items.isEmpty()) {
            val svc = openGmailForAutomation() ?: return false
            if (GmailSessionCache.isEmpty()) refreshGmailUnread(svc, account)
            items = GmailSessionCache.resolveAll(sender)
            if (items.isEmpty()) {
                // Compound hints ("Jia from Unstop") search as free text inside
                // unread mail instead of Gmail's from: filter.
                val query = GmailSessionCache.searchQuery(sender)
                val rows = withContext(Dispatchers.IO) {
                    svc.gmailSearchBlocking("is:unread $query")
                    svc.gmailCollectUnreadBlocking(10, 2)
                }
                val safe = rows
                    .filterNot { GmailPrivacy.isSensitive(it.sender, it.subject, it.snippet) }
                    .map { GmailSessionCache.Item(0, it.sender, it.subject, it.snippet) }
                if (safe.isNotEmpty()) {
                    GmailSessionCache.save(
                        GmailSessionCache.all() + safe,
                        GmailSessionCache.skippedCount()
                    )
                    items = GmailSessionCache.resolveAll(sender)
                }
            }
        }
        if (items.isEmpty()) {
            speak("I couldn't find any readable mail from $sender, sir.", force = true)
            return false
        }
        val summaries = summariseGmailItems(items.take(5))
        val lines = summaries.mapIndexed { index, summary ->
            "${ordinalWord(index + 1)} email: $summary"
        }
        speak(lines.joinToString(" "), force = true)
        return true
    }

    /**
     * One spoken sentence per email, produced by the cloud model and capped at
     * 18 words. Only non-sensitive cached items are sent; if the model is
     * offline every line falls back to "{Sender}: {subject}".
     */
    private suspend fun summariseGmailItems(
        items: List<GmailSessionCache.Item>
    ): List<String> {
        val safe = items.filterNot {
            GmailPrivacy.isSensitive(it.sender, it.subject, it.snippet)
        }
        if (safe.isEmpty()) return emptyList()
        val prompt = buildString {
            append("Summarise these unread emails in order.\n")
            safe.forEachIndexed { index, item ->
                append("\n${index + 1}. Sender: ")
                append(GmailSessionCache.cleanSender(item.sender))
                append("\nSubject: ")
                append(item.subject.ifBlank { "(no subject)" })
                append("\nPreview: ")
                append(oneLine(item.snippet.ifBlank { "(no preview)" }, 220))
                append("\n")
            }
        }
        val raw = withContext(Dispatchers.IO) {
            Brain.completePlain(
                BrainPrompts.ONE_LINE_EMAIL_SUMMARY_SYSTEM,
                prompt,
                maxTokens = 600
            )
        }
        val parsed = EmailComposer.parseSummaryLines(raw, safe.size)
        return safe.mapIndexed { index, item ->
            parsed.getOrElse(index) { "" }.ifBlank {
                EmailComposer.fallbackEmailLine(item.sender, item.subject)
            }
        }
    }

    private suspend fun gmailDraftReply(args: JSONObject): Boolean {
        val target = clean(args.optString("target_hint"))
        val casual = clean(args.optString("casual_message"))
        if (casual.isBlank()) {
            speak("What should the reply say, sir?")
            return false
        }
        val svc = openGmailForAutomation() ?: return false
        if (GmailSessionCache.isEmpty()) refreshGmailUnread(svc)

        var chosen = GmailSessionCache.resolve(target)
        if (chosen == null) {
            val rows = withContext(Dispatchers.IO) {
                svc.gmailSearchBlocking("is:unread")
                svc.gmailCollectUnreadBlocking(25, 3)
            }
            val safe = rows
                .filterNot { GmailPrivacy.isSensitive(it.sender, it.subject, it.snippet) }
                .map { GmailSessionCache.Item(0, it.sender, it.subject, it.snippet) }
            GmailSessionCache.save(
                GmailSessionCache.all() + safe,
                GmailSessionCache.skippedCount() +
                    (rows.size - safe.size)
            )
            chosen = GmailSessionCache.resolve(target)
        }
        val item = chosen
        if (item == null) {
            speak("I couldn't find that mail, sir.", force = true)
            return false
        }
        if (GmailPrivacy.isSensitive(item.sender, item.subject, item.snippet)) {
            speak("That is a bank or security alert, so I won't open or reply to it, sir.", force = true)
            return false
        }

        withContext(Dispatchers.IO) { svc.gmailOpenMessageBlocking(item.subject) }
        val body = polishReply(casual, item.subject, item.snippet)
        val typed = withContext(Dispatchers.IO) { svc.gmailReplyDraftBlocking(body) }
        if (!typed) {
            speak("I opened the mail but couldn't type the reply, sir.", force = true)
            return false
        }
        speak(
            "I've drafted a formal reply in Gmail for you to review, sir. I have not sent it.",
            force = true
        )
        return true
    }

    private suspend fun polishReply(
        casual: String,
        subject: String,
        snippet: String
    ): String {
        val raw = withContext(Dispatchers.IO) {
            Brain.completePlain(
                BrainPrompts.FORMAL_REPLY_SYSTEM,
                BrainPrompts.formalReplyUser(casual, subject, snippet)
            )
        }
        return raw?.trim().orEmpty().ifBlank { EmailComposer.fallbackFormal(casual) }
    }

    private suspend fun gmailComposeDraft(args: JSONObject): Boolean {
        val rawRecipient = clean(args.optString("recipient"))
        if (rawRecipient.isBlank()) {
            speak("Whom should I address the mail to, sir?")
            return false
        }
        val recipient = resolveRecipientEmail(rawRecipient)
        if (recipient.isNullOrBlank()) {
            speak("I couldn't work out the email address for $rawRecipient, sir.", force = true)
            return false
        }
        val subject = clean(args.optString("subject"))
        val message = clean(args.optString("message"))
        if (GmailDraftComposer.needsContent(subject, message)) {
            pendingGmailCompose = PendingGmailCompose(recipient, subject, message)
            startGmailComposeTimeout()
            setActivity("confirm")
            speak("What should the subject and message say, sir?", force = true)
            return true
        }
        return composeAndDraft(recipient, subject, message)
    }

    /** A raw address, a spoken address, a saved contact email, or Gmail's chips. */
    private suspend fun resolveRecipientEmail(raw: String): String? {
        val direct = EmailHelper.emailOrNull(raw)
        if (direct != null) return direct
        if (EmailHelper.looksSpokenEmail(raw)) {
            val normalized = EmailHelper.normalizeSpokenEmail(raw)
            if (EmailHelper.isEmail(normalized)) return normalized
        }
        val saved = withContext(Dispatchers.IO) {
            ContactsHelper.findEmailByName(this@AssistantService, raw)
        }
        if (saved != null) return saved.email
        // Last resort: hand the name to Gmail's To-field autocomplete chip.
        return raw.trim().takeIf { it.isNotBlank() }
    }

    private suspend fun composeAndDraft(
        recipient: String,
        subject: String,
        message: String
    ): Boolean {
        val casual = message.ifBlank { subject }
        if (casual.isBlank()) {
            speak("What should the mail say, sir?")
            return false
        }
        if (packageManager.getLaunchIntentForPackage(GMAIL_PACKAGE) == null) {
            speak("Gmail isn't installed, sir.", force = true)
            return false
        }
        val raw = withContext(Dispatchers.IO) {
            Brain.completePlain(
                BrainPrompts.FORMAL_COMPOSE_SYSTEM,
                BrainPrompts.formalComposeUser(casual, recipient)
            )
        }
        val fallbackSubject = subject.ifBlank { EmailComposer.subjectFor(casual) }
        val (brainSubject, brainBody) = EmailComposer.parseComposed(raw, fallbackSubject)
        val draft = GmailDraftComposer.compose(
            recipient = recipient,
            subject = subject,
            message = message,
            modelSubject = brainSubject,
            modelBody = brainBody
        )
        // Compose directly with Gmail's currently active account. The mailto:
        // intent fills To, Subject and Body natively, so no account prompt and
        // no fragile chip typing are needed.
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse(GmailDraftComposer.mailto(draft)))
            .setPackage(GMAIL_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (!launched) {
            speak("I couldn't open Gmail's compose screen, sir.", force = true)
            return false
        }
        openedThisCommand = true
        lastOpenedPkg = GMAIL_PACKAGE
        JulyAccessibilityService.instance?.allowPackage(GMAIL_PACKAGE)

        val filled = withContext(Dispatchers.IO) {
            val svc = JulyAccessibilityService.instance ?: return@withContext false
            svc.gmailEnsureComposeDraftBlocking(draft.recipient, draft.subject, draft.body)
        }
        if (!filled) {
            speak(
                "I opened the draft to $recipient, but please check the To, subject " +
                    "and body on screen, sir.",
                force = true
            )
            return true
        }
        speak(
            "I've prepared the email draft to $recipient, sir. " +
                "Please review it on screen.",
            force = true
        )
        return true
    }

    private fun handleGmailComposeReply(text: String) {
        val pending = pendingGmailCompose ?: return
        if (isNo(text)) {
            clearPendingGmailCompose()
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val message = text.trim()
        if (message.isBlank()) {
            speak("What should the subject and message say, sir?", force = true)
            return
        }
        clearPendingGmailCompose()
        scope.launch {
            composeAndDraft(pending.recipient, pending.subject, message)
            afterCommand()
        }
    }

    private fun startGmailComposeTimeout() {
        confirmationJob?.cancel()
        confirmationJob = scope.launch {
            delay(GMAIL_COMPOSE_TIMEOUT_MS)
            if (pendingGmailCompose != null) {
                clearPendingGmailCompose()
                speak("Leaving the draft for later, sir.", force = true) { afterCommand() }
            }
        }
    }

    private fun clearPendingGmailCompose() {
        pendingGmailCompose = null
        confirmationJob?.cancel()
        confirmationJob = null
    }

    // ------------------------------------------------------------------ Google Drive

    private suspend fun switchGoogleAccount(args: JSONObject): Boolean {
        val hint = EmailHelper.normalizeAccountHint(clean(args.optString("account_hint")))
        if (hint.isBlank()) {
            speak("Which account should I switch to, sir?")
            return false
        }
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val target = GoogleAccountTarget.infer(
            explicit = clean(args.optString("target_app")),
            commandText = lastCommand,
            foregroundPackage = svc.currentPackage(),
            previousSteps = if (chainGmailTarget) listOf("gmail") else emptyList()
        )
        val gmail = target == GoogleAccountTarget.GMAIL
        val pkg = if (gmail) GMAIL_PACKAGE else DRIVE_PACKAGE
        val appName = if (gmail) "Gmail" else "Google Drive"
        if (packageManager.getLaunchIntentForPackage(pkg) == null) {
            speak("$appName isn't installed, sir.")
            return false
        }
        if (svc.currentPackage() != pkg) {
            if (!launchPackage(pkg)) {
                speak("I couldn't open $appName, sir.")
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
        if (gmail) {
            val outcome = withContext(Dispatchers.IO) {
                svc.gmailSwitchAccountOutcomeBlocking(hint)
            }
            return when {
                outcome.alreadyActive -> {
                    val active = outcome.accountLabel.ifBlank { hint }
                    speak("You are already switched to $active, sir.")
                    true
                }
                outcome.switched -> {
                    // Mail cached from the previous account must not leak.
                    GmailSessionCache.clear()
                    speak("Switched to $hint on $appName, sir.")
                    true
                }
                else -> {
                    speak("I couldn't find the account $hint on $appName, sir.", force = true)
                    false
                }
            }
        }
        val ok = withContext(Dispatchers.IO) { svc.driveSwitchAccountBlocking(hint) }
        if (ok) speak("Switched to $hint on $appName, sir.")
        else speak("I couldn't find the account $hint on $appName, sir.", force = true)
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
        // Gallery requests follow Gallery → Albums → Photos, never an
        // alphabetical launcher guess.
        if (GalleryPriority.isGalleryRequest(spoken)) {
            val pick = GalleryPriority.pick(spoken, installedLauncherApps())
            if (pick != null) {
                lastAppMatches = emptyList()
                return openResolvedApp(pick)
            }
        }
        val resolved = resolveApp(spoken)
        if (resolved == null) {
            speak("I'm afraid I couldn't find $spoken, sir.")
            return false
        }
        if (lastAppMatches.size > 1) {
            pendingAppChoice = PendingAppChoice(lastAppMatches)
            startAppChoiceTimeout()
            setActivity("confirm")
            val names = lastAppMatches.joinToString(", ") { it.label }
            speak(
                "I found multiple matching apps, sir: $names. Which one should I open?",
                force = true
            )
            return true
        }
        val (pkg, label) = resolved
        return openResolvedApp(PackageResolver.Launchable(label, pkg))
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
        val mode = clean(args.optString("mode")).lowercase(Locale.US).ifBlank { "send" }
        if (message.isEmpty()) {
            speak("What should the message say, sir?")
            return false
        }
        val editing = mode == "append" || mode == "append_and_send" ||
            mode == "replace_all_and_send" || mode == "replace_all_send"
        if (editing) {
            val target = contact.ifBlank { lastWhatsAppContact }
            if (target.isBlank() && !(JulyAccessibilityService.instance?.isWhatsAppForeground() == true)) {
                speak(
                    "Open the WhatsApp chat first, or tell me the contact, sir.",
                    force = true
                )
                return false
            }
            return performWhatsAppEdit(target, message, mode)
        }

        if (contact.isEmpty()) {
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
            return performWhatsApp(contact, message, contact, spokenDigits, mode)
        }

        val matches = ContactsHelper.preferExact(
            resolveContacts(contact),
            contact,
            MyPeople.find(contact)
        )
        if (matches.isEmpty()) {
            speak("I couldn't find $contact in your contacts, sir. Tell me the number.")
            return false
        }
        if (ContactsHelper.isAmbiguous(matches)) {
            return askContactChoice(matches, message, query = contact)
        }
        val best = matches.first()
        return performWhatsApp(best.name, message, contact, best.number, mode)
    }

    /**
     * Opens the chat, reads whatever is already in the message box, and either
     * appends the new text (kept as a draft) or clears it and sends the new
     * text. The existing message is never overwritten for "also add ...".
     */
    private suspend fun performWhatsAppEdit(
        contact: String,
        message: String,
        mode: String
    ): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
        if (!svc.isWhatsAppForeground()) {
            val digits = DirectDial.parse(contact)?.digits
                ?: resolveContacts(contact).firstOrNull()?.let {
                    ContactsHelper.normalizeNumber(it.number)
                }
            if (digits.isNullOrBlank() || !Messaging.openWhatsAppChat(this, digits, "")) {
                speak("I couldn't open the WhatsApp chat with $contact, sir.", force = true)
                return false
            }
        }
        waPackages.forEach { svc.allowPackage(it) }
        val replace = mode.startsWith("replace")
        val appendSend = mode == "append_and_send"
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForWhatsAppMessageBox(8_000)) return@withContext false
            if (replace) {
                if (!svc.replaceWhatsAppMessage(message)) return@withContext false
                if (!svc.waitForMessageText(message, 3_000)) return@withContext false
                if (!svc.waitForSendButton(4_000)) return@withContext false
                if (!svc.clickSendButtonBlocking(4)) return@withContext false
                svc.waitForWhatsAppMessageCleared(2_000)
            } else {
                if (!svc.appendWhatsAppMessage(message)) return@withContext false
                if (appendSend) {
                    if (!svc.waitForMessageText(message, 3_000)) return@withContext false
                    if (!svc.waitForSendButton(4_000)) return@withContext false
                    if (!svc.clickSendButtonBlocking(4)) return@withContext false
                    svc.waitForWhatsAppMessageCleared(2_000)
                } else {
                    true
                }
            }
        }
        if (!ok) {
            speak("I couldn't update the WhatsApp message, sir. Please check the chat.", force = true)
            return false
        }
        if (replace) {
            speak("Cleared the old text and sent your message to $contact, sir.", force = true)
        } else if (appendSend) {
            speak("Added it to the message and sent it, sir.", force = true)
        } else {
            speak("I added it to the message, sir. I haven't sent it.", force = true)
        }
        return true
    }

    /** Open-chat and voice/video-call WhatsApp actions. */
    private suspend fun whatsAppAction(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).lowercase(Locale.US)
        val spoken = clean(args.optString("contact"))
        if (spoken.isEmpty()) {
            speak("Who should I open on WhatsApp, sir?")
            return false
        }
        val direct = DirectDial.parse(spoken)
        if (direct != null) {
            return performWhatsAppAction(
                ContactsHelper.Match(spoken, direct.digits),
                spoken,
                action
            )
        }
        val matches = ContactsHelper.preferExact(
            resolveContacts(spoken),
            spoken,
            MyPeople.find(spoken)
        )
        if (matches.isEmpty()) {
            // Calls can still search WhatsApp by the MyPeople-resolved name even
            // when no phonebook number is available.
            if (action == "voice_call" || action == "video_call") {
                val resolved = MyPeople.find(spoken).firstOrNull()
                if (!resolved.isNullOrBlank()) {
                    return performWhatsAppAction(
                        ContactsHelper.Match(resolved, ""),
                        spoken,
                        action
                    )
                }
            }
            speak("I couldn't find $spoken in your contacts, sir.", force = true)
            return false
        }
        if (ContactsHelper.isAmbiguous(matches)) {
            return askWhatsAppChoice(matches, action, spoken)
        }
        return performWhatsAppAction(matches.first(), spoken, action)
    }

    /** Asks which of several WhatsApp contacts to use, accepting ordinals. */
    private fun askWhatsAppChoice(
        matches: List<ContactsHelper.Match>,
        action: String,
        spoken: String
    ): Boolean {
        val options = matches.take(MAX_CONTACT_CHOICES)
        pendingWhatsAppChoice = PendingWhatsAppChoice(options, action, spoken)
        startContactChoiceTimeout()
        setActivity("confirm")
        val names = options.mapIndexed { index, match -> "${index + 1}. ${match.name}" }
            .joinToString(", ")
        speak("I found $names. Which one, sir? You can say the first one.", force = true)
        return true
    }

    /** Handles a name or "1st one"/"second"/"number 1" reply to the WhatsApp prompt. */
    private fun handleWhatsAppChoice(text: String) {
        val pending = pendingWhatsAppChoice ?: return
        if (isNo(text)) {
            clearPendingContact()
            speak("Very well, sir.", force = true) { afterCommand() }
            return
        }
        val chosen = ContactsHelper.pick(pending.matches, text)
            ?: ordinalPick(pending.matches, text)
        if (chosen == null) {
            val names = pending.matches.mapIndexed { index, match ->
                "${index + 1}. ${match.name}"
            }.joinToString(", ")
            speak("Which one, sir? $names.", force = true)
            return
        }
        clearPendingContact()
        AuditLog.add("confirm", "chose ${chosen.name} on WhatsApp")
        scope.launch {
            performWhatsAppAction(chosen, chosen.name, pending.action)
            afterCommand()
        }
    }

    private enum class WhatsAppCallOutcome { STARTED, AMBIGUOUS, FAILED }

    /** Opens the chat and optionally starts a voice/video call. */
    private suspend fun performWhatsAppAction(
        target: ContactsHelper.Match,
        spoken: String,
        action: String
    ): Boolean {
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first.")
            return false
        }
        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
        if (action == "voice_call" || action == "video_call") {
            // Always resolve the MyPeople alias ("kissah" -> "Krishna") BEFORE
            // searching WhatsApp; never type the raw spoken alias.
            val myPeopleResolved = MyPeople.entryFor(spoken)?.contactName?.trim().orEmpty()
            val contactName = WhatsAppContactRouting.searchQuery(
                spoken,
                MyPeople.entries(),
                target.name
            ).ifEmpty { spoken.trim() }
            if (contactName.isEmpty()) {
                speak("Who should I call on WhatsApp, sir?", force = true)
                return false
            }
            val launched = (isPackageInstalled("com.whatsapp") && launchPackage("com.whatsapp")) ||
                (isPackageInstalled("com.whatsapp.w4b") && launchPackage("com.whatsapp.w4b"))
            if (!launched) {
                speak("I couldn't open WhatsApp, sir.", force = true)
                return false
            }
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_call_contact",
                contactName,
                true,
                "myPeople=$myPeopleResolved target=${target.name} spoken=$spoken " +
                    "search=$contactName action=$action"
            )
            lastWhatsAppContact = contactName
            waPackages.forEach { svc.allowPackage(it) }
            openedThisCommand = true
            lastOpenedPkg = "com.whatsapp"
            val outcome = withContext(Dispatchers.IO) {
                if (!svc.waitForPackageAny(waPackages, 12_000)) {
                    return@withContext WhatsAppCallOutcome.FAILED
                }
                svc.waitForScreenSettle(2_500)
                svc.dismissWhatsAppDialogs()
                when (svc.openWhatsAppChatByNameBlocking(contactName)) {
                    JulyAccessibilityService.WhatsAppChatOpenResult.OPENED -> {
                        val started = svc.startWhatsAppCallBlocking(
                            video = action == "video_call"
                        )
                        if (started) WhatsAppCallOutcome.STARTED
                        else WhatsAppCallOutcome.FAILED
                    }
                    JulyAccessibilityService.WhatsAppChatOpenResult.AMBIGUOUS ->
                        WhatsAppCallOutcome.AMBIGUOUS
                    JulyAccessibilityService.WhatsAppChatOpenResult.NOT_FOUND ->
                        WhatsAppCallOutcome.FAILED
                }
            }
            return when (outcome) {
                WhatsAppCallOutcome.STARTED -> {
                    // Silent auto-pause: never speak over the WhatsApp call.
                    enterAutoPause(AutoPauseTrigger.WHATSAPP_CALL)
                    true
                }
                WhatsAppCallOutcome.AMBIGUOUS -> {
                    speak(
                        "Which one, sir? I found more than one contact named $contactName.",
                        force = true
                    )
                    false
                }
                WhatsAppCallOutcome.FAILED -> {
                    speak(
                        "I couldn't start the call with $contactName on WhatsApp, sir.",
                        force = true
                    )
                    false
                }
            }
        }
        val digits = ContactsHelper.normalizeNumber(target.number)
        if (digits.length < 7) {
            speak("I don't have a usable number for ${target.name}, sir.", force = true)
            return false
        }
        if (!Messaging.openWhatsAppChat(this, digits, "")) {
            speak("I couldn't open WhatsApp, sir.", force = true)
            return false
        }
        lastWhatsAppContact = target.name
        waPackages.forEach { svc.allowPackage(it) }
        openedThisCommand = true
        lastOpenedPkg = "com.whatsapp"
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackageAny(waPackages, 12_000)) return@withContext false
            if (!svc.waitForWhatsAppMessageBox(10_000)) return@withContext false
            svc.dismissWhatsAppDialogs()
            val candidates = listOf(target.name, spoken)
                .map { it.trim() }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.US) }
            svc.whatsAppChatMatches(candidates, digits)
        }
        if (ok) {
            speak("Opened your chat with ${target.name}, sir.")
        } else {
            speak("I couldn't open that chat on WhatsApp, sir.", force = true)
        }
        return ok
    }

    /**
     * Opens the camera, optionally switching Photo/Video mode or the lens.
     * Recording only starts for explicit "record" commands; opening or
     * switching never taps the shutter.
     */
    private suspend fun cameraControl(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).ifBlank { "open" }.lowercase(Locale.US)
        val recording = action.startsWith("record")
        val requestedMode = clean(args.optString("mode")).lowercase(Locale.US)
            .takeIf { it == "video" || it == "photo" }
        val requestedLens = clean(args.optString("lens")).lowercase(Locale.US)
            .takeIf { it == "front" || it == "back" }
        val front = requestedLens == "front" ||
            action == "record_front" || action.contains("front")
        val svc = JulyAccessibilityService.instance
        val video = recording || requestedMode == "video"
        val launched = if (video) {
            val intent = Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent); true }.getOrDefault(false)
        } else {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent); true }.getOrDefault(false)
        }
        if (!launched) {
            val fallback = resolveApp("camera")
            if (fallback == null || !launchPackage(fallback.first)) {
                speak("I couldn't open the camera, sir.", force = true)
                return false
            }
        }
        openedThisCommand = true
        val pkg = svc?.currentPackage().orEmpty().ifBlank { "camera" }
        lastOpenedPkg = pkg
        if (svc == null) {
            speak("Please turn on the accessibility service first.", force = true)
            return false
        }
        if (recording) {
            val ok = withContext(Dispatchers.IO) {
                if (!svc.waitForPackageAny(CAMERA_PACKAGES, 12_000)) {
                    // The camera may be an OEM package outside the known list.
                    Thread.sleep(1_500)
                }
                svc.waitForScreenSettle(2_500)
                // Video mode first (and verified), then optional front flip,
                // then re-verify Video mode. Record is NEVER auto-tapped: the
                // user records manually and a single pill tap resumes July.
                svc.prepareCameraVideoBlocking(front)
            }
            if (ok) {
                // Silent auto-pause: no spoken confirmation; stay PAUSED until
                // the user taps the floating pill.
                enterAutoPause(AutoPauseTrigger.CAMERA_RECORDING)
            } else {
                speak("I opened the camera but couldn't switch to video mode, sir.", force = true)
            }
            return ok
        }

        // Mode/lens only: settle on the live preview and never tap Record.
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackageAny(CAMERA_PACKAGES, 12_000)) {
                Thread.sleep(1_500)
            }
            svc.waitForScreenSettle(2_000)
            svc.cameraPrepareBlocking(requestedMode, requestedLens)
        }
        when {
            !ok -> speak("I opened the camera, sir.", force = true)
            requestedLens == "front" && requestedMode == "video" ->
                speak("Camera is ready in video mode with the front camera, sir.", force = true)
            requestedLens == "front" ->
                speak("Camera is ready with the front camera, sir.", force = true)
            requestedLens == "back" ->
                speak("Camera is ready with the back camera, sir.", force = true)
            requestedMode == "video" ->
                speak("Camera is ready in video mode, sir.", force = true)
            requestedMode == "photo" ->
                speak("Camera is ready in photo mode, sir.", force = true)
            else -> speak("Opening the camera, sir.")
        }
        return true
    }

    /**
     * Searches YouTube and opens the channel page. With recent=true it also
     * opens the channel's Videos tab and plays the topmost recent upload.
     */
    private suspend fun openYouTubeChannel(args: JSONObject): Boolean {
        val channel = clean(args.optString("channel"))
        if (channel.isEmpty()) return false
        val recent = args.optBoolean("recent", false)
        val pkg = "com.google.android.youtube"
        val svc = JulyAccessibilityService.instance
        if (!launchPackage(pkg)) {
            speak("YouTube isn't installed, sir.", force = true)
            return false
        }
        if (svc == null) {
            speak("Please turn on the accessibility service first.", force = true)
            return false
        }
        svc.allowPackage(pkg)
        openedThisCommand = true
        lastOpenedPkg = pkg
        val ok = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(pkg, 12_000)) return@withContext false
            svc.waitForScreenSettle(3_000)
            if (recent) svc.openYouTubeChannelRecentBlocking(channel)
            else svc.openYouTubeChannelBlocking(channel)
        }
        if (ok) {
            speak(
                if (recent) "Playing the latest video from $channel on YouTube, sir."
                else "Opened $channel videos on YouTube, sir."
            )
        } else {
            speak(
                if (recent) "I couldn't find a recent video from $channel on YouTube, sir."
                else "I couldn't find the $channel channel on YouTube, sir.",
                force = true
            )
        }
        return ok
    }

    /**
     * Opens the resolved chat with WhatsApp's phone-number deep link, then types
     * and sends. It never searches or scrolls the chat list.
     */
    private suspend fun performWhatsApp(
        contact: String,
        message: String,
        originalName: String = contact,
        number: String = "",
        mode: String = "send"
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
        lastWhatsAppContact = contact
        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
        waPackages.forEach { svc.allowPackage(it) }
        val draftOnly = mode == "draft"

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
            if (draftOnly) return@withContext true
            if (!svc.waitForSendButton(4_000)) return@withContext false
            if (!svc.clickSendButtonBlocking(4)) return@withContext false
            if (svc.waitForWhatsAppMessageCleared(1_500)) return@withContext true
            // Retry once if WhatsApp swallowed the first click.
            svc.clickSendButtonBlocking(3) && svc.waitForWhatsAppMessageCleared(1_500)
        }
        if (ok) {
            speak(
                if (draftOnly) "I've typed the message to $contact, sir. I haven't sent it."
                else "Message delivered to $contact, sir."
            )
        } else {
            speak("I'm afraid I couldn't finish the message, sir. Please check WhatsApp.")
        }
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
            // 1. Saved friend aliases always win over fuzzy contact search.
            for (entry in MyPeople.match(spoken)) {
                for (match in ContactsHelper.findAll(this@AssistantService, entry.contactName)) {
                    found.putIfAbsent(match.number, match)
                }
            }
            if (found.isEmpty()) {
                // 2. Fall back to the Android contacts address book.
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
        val sim = if (args.has("sim")) args.optInt("sim").takeIf { it in 1..2 } else null

        // A spoken phone number bypasses the phonebook entirely. Names keep the
        // existing three-tier resolver below unchanged.
        DirectDial.parse(query)?.let { target ->
            if (!AppSettings.state.value.allowCalls) {
                speak("Calls are turned off in settings.", force = true)
                return false
            }
            return dialNumber(target.tel, target.spoken, sim, announce = false)
        }

        if (!ContactsHelper.hasPermission(this) &&
            !ContactsHelper.hasCallLogPermission(this) &&
            query.none { it.isDigit() }
        ) {
            speak("I need contacts permission to find $query.", force = true)
            return false
        }

        // Tier 1 also accepts MyPeople aliases as exact matches.
        val aliases = MyPeople.find(query)
        val matches = resolveContacts(query)
        val recent = withContext(Dispatchers.IO) {
            ContactsHelper.recentCallers(this@AssistantService, query, aliases)
        }
        val resolution = ContactsHelper.resolveCall(query, matches, recent, aliases)
        val best = resolution.best
        if (best == null) {
            speak("I'm afraid I couldn't find $query in your contacts or recent calls, sir.")
            return false
        }

        return when (resolution.tier) {
            ContactsHelper.CallTier.EXACT, ContactsHelper.CallTier.RECENT ->
                askCallConfirmation(
                    best,
                    query = query,
                    exact = resolution.tier == ContactsHelper.CallTier.EXACT,
                    sim = sim
                )
            ContactsHelper.CallTier.CANDIDATES -> {
                AuditLog.add(
                    "confirm",
                    "candidate contacts for $query (${resolution.matches.size})"
                )
                askContactChoice(resolution.matches, query = query, sim = sim)
            }
            ContactsHelper.CallTier.NONE -> {
                speak("I'm afraid I couldn't find $query, sir.")
                false
            }
        }
    }

    /**
     * Never dials a misheard name straight away. Stores the resolved number and
     * asks a one-line confirmation; "yes", "call" or "confirm" dials it.
     */
    private fun askCallConfirmation(
        match: ContactsHelper.Match,
        query: String,
        exact: Boolean,
        sim: Int?
    ): Boolean {
        pendingDial = PendingDial(match.number, match.name, sim)
        startPendingDialTimeout()
        setActivity("confirm")
        val prompt = if (exact) {
            "Should I call ${match.name}, sir?"
        } else {
            "I didn't find an exact match for $query, did you mean ${match.name} " +
                "from your recent calls?"
        }
        speak(prompt, force = true)
        return true
    }

    private fun dialNumber(
        number: String,
        label: String,
        sim: Int? = null,
        announce: Boolean = true
    ): Boolean {
        if (!AppSettings.state.value.allowCalls) {
            speak("Calls are turned off in settings.", force = true)
            return false
        }
        val canCall = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val uri = Uri.parse("tel:$number")
        var fired = false

        if (canCall) {
            val telecom = getSystemService(TelecomManager::class.java)
            fired = runCatching {
                if (telecom == null) false
                else {
                    telecom.placeCall(uri, Bundle())
                    true
                }
            }.getOrDefault(false)
        }

        if (!fired) {
            val intent = Intent(
                if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, uri
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
            if (!ok) {
                speak("I could not start the call.", force = true)
                return false
            }
            fired = true
        }

        // A real ACTION_CALL hands the audio route to the phone. Silence July
        // immediately so no queued sentence talks over the call.
        if (canCall) beginCallSilence()

        // A dual-SIM phone may show a picker after the call intent. Give it
        // 900 ms to appear, then choose the requested SIM or ask which one.
        main.postDelayed({ handleSimPicker(label, sim) }, SIM_PICKER_DELAY_MS)
        if (!announce) return true
        if (!canCall) speak("Opening the dialer for $label, sir.")
        return true
    }

    /**
     * Silently auto-pauses the moment an outgoing call is placed, before
     * CALL_STATE_OFFHOOK arrives. No timer resumes listening afterwards.
     */
    private fun beginCallSilence() {
        pauseMicForCall()
    }

    /** Selects a SIM slot, or asks "SIM 1 or SIM 2?" when none was spoken. */
    private fun handleSimPicker(label: String, sim: Int?) {
        if (!running) return
        val svc = JulyAccessibilityService.instance ?: return
        val visible = runCatching { svc.simPickerVisibleBlocking() }.getOrDefault(false)
        if (!visible) return
        if (sim != null) {
            val chosen = runCatching { svc.chooseSimBlocking(sim) }.getOrDefault(false)
            if (chosen) {
                speak("Using SIM $sim, sir.", force = true)
            } else {
                speak("I couldn't choose SIM $sim, sir.", force = true)
            }
            return
        }
        pendingSim = PendingSimChoice(label)
        startPendingSimTimeout()
        setActivity("confirm")
        speak("SIM 1 or SIM 2, sir?", force = true)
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
                withContext(Dispatchers.IO) {
                    delay(900)
                    waitForOffhook(1200)
                    applySpeakerphone(true)
                    if (!speakerRoutingVerified()) {
                        // Some dialers keep speaker behind their own button.
                        JulyAccessibilityService.instance?.enableSpeakerFromUiBlocking()
                    }
                }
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
            telecom || svc.declineCallBlocking()
        }
        if (!ok) speak("I could not find the call buttons.")
        return ok
    }

    /** Waits briefly for CALL_STATE_OFFHOOK before touching the audio route. */
    private fun waitForOffhook(timeoutMs: Long): Boolean {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = runCatching {
                getSystemService(TelephonyManager::class.java)?.callState
            }.getOrNull()
            if (state == TelephonyManager.CALL_STATE_OFFHOOK) return true
            Thread.sleep(100)
        }
        return false
    }

    /** Speaker is audible when either the legacy flag or the route says so. */
    private fun speakerRoutingVerified(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        if (runCatching { am.isSpeakerphoneOn }.getOrDefault(false)) return true
        return Build.VERSION.SDK_INT >= 31 &&
            runCatching { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                .getOrDefault(false)
    }

    /**
     * Power-button behaviour: silence the ringer/vibration without answering
     * or declining. Tries the system API, then lowers the ring stream (the
     * original level is restored when the call ends) and taps a visible
     * Silence button as a last resort.
     *
     * silenceRinger() is annotated as needing MODIFY_PHONE_STATE, which only
     * system apps hold; OEM ROMs that expose it throw SecurityException, so the
     * call is wrapped and the ring-volume/UI fallbacks below always run.
     */
    @SuppressLint("MissingPermission")
    private fun silenceCall(): Boolean {
        if (!AppSettings.state.value.allowCalls) {
            speak("Calls are turned off in settings.")
            return false
        }
        var silenced = false
        if (Build.VERSION.SDK_INT >= 27) {
            silenced = runCatching {
                getSystemService(TelecomManager::class.java)?.silenceRinger()
                true
            }.getOrDefault(false)
        }
        val am = getSystemService(AudioManager::class.java)
        if (am != null) {
            @Suppress("DEPRECATION")
            val normal = am.ringerMode == AudioManager.RINGER_MODE_NORMAL
            if (normal) {
                if (silencedRingerVolume < 0) {
                    silencedRingerVolume = runCatching { am.getStreamVolume(AudioManager.STREAM_RING) }
                        .getOrDefault(0)
                }
                repeat(8) {
                    runCatching {
                        am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_LOWER, 0)
                    }
                }
                silenced = true
            }
        }
        val uiSilenced = JulyAccessibilityService.instance?.silenceRingerFromUiBlocking() == true
        return if (silenced || uiSilenced) {
            speak("Silenced, sir.", force = true)
            true
        } else {
            speak("I couldn't silence the ringtone, sir.", force = true)
            false
        }
    }

    /**
     * Registers for call-state changes. READ_PHONE_STATE is required; without it
     * the callback simply never fires and everything else keeps working.
     */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun registerPhoneStateListener() {
        if (phoneStateListener != null) return
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return
        val tm = getSystemService(TelephonyManager::class.java) ?: return
        val listener = object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                handleCallState(state, phoneNumber)
            }
        }
        phoneStateListener = listener
        runCatching {
            tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }.onFailure { Log.w(TAG, "Phone state listener failed", it) }
    }

    @Suppress("DEPRECATION")
    private fun unregisterPhoneStateListener() {
        val listener = phoneStateListener ?: return
        phoneStateListener = null
        runCatching {
            getSystemService(TelephonyManager::class.java)
                ?.listen(listener, PhoneStateListener.LISTEN_NONE)
        }
    }

    private fun handleCallState(state: Int, number: String?) {
        main.post {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> onIncomingRinging(number)
                TelephonyManager.CALL_STATE_OFFHOOK -> onCallConnected()
                TelephonyManager.CALL_STATE_IDLE -> onCallEnded()
            }
        }
    }

    /** Announces the caller and opens a short command window while ringing. */
    private fun onIncomingRinging(number: String?) {
        if (ringing || inCall) return
        ringing = true
        scope.launch {
            val caller = withContext(Dispatchers.IO) {
                ContactsHelper.displayNameForNumber(this@AssistantService, number)
                    ?: "an unknown number"
            }
            if (!running || !ringing) return@launch
            isAwake = true
            callListeningUntil = SystemClock.elapsedRealtime() + CALL_LISTEN_WINDOW_MS
            scheduleSleep()
            setActivity("incoming")
            updateStatus("Incoming call")
            // speak() requests transient focus, briefly ducking the ringtone.
            speak("Incoming call from $caller, sir.", force = true)
            ensureListeningForCall()
        }
    }

    /** Starts listening if the ring caught July idle. */
    private fun ensureListeningForCall() {
        if (!running || !isReady || isPausedForCall) return
        if (capturing || systemAsrRunning || live != null) return
        startListeningSource()
    }

    /** CALL_STATE_OFFHOOK: hand the microphone over to the phone call. */
    private fun onCallConnected() {
        if (inCall) return
        inCall = true
        ringing = false
        clearPendingSim()
        runCatching { VoiceOutput.stop() }
        isSpeaking = false
        onSpeechDone = null
        pauseMicForCall()
    }

    private fun pauseMicForCall() {
        if (isPausedForCall && AssistantState.pillState.value == PillState.PAUSED) return
        clearPendingContact()
        clearPendingDial()
        clearPendingSim()
        enterAutoPause(AutoPauseTrigger.PHONE_CALL)
    }

    /** CALL_STATE_IDLE: restore the ringer and resume listening a second later. */
    private fun onCallEnded() {
        val wasInCall = inCall
        val wasRinging = ringing
        inCall = false
        ringing = false
        if (!wasInCall && !wasRinging) return
        restoreRingerVolume()
        if (wasInCall) {
            // Deliberately stay PAUSED: no timer auto-resumes after a call.
            // Only a manual tap on the floating pill returns July to LIVE.
            return
        } else {
            isPausedForCall = false
            isAwake = true
            scheduleSleep()
            setActivity(if (isReady) "listening" else "idle")
            updateStatus(defaultIdleStatus())
        }
    }

    private fun restoreRingerVolume() {
        val original = silencedRingerVolume
        if (original < 0) return
        silencedRingerVolume = -1
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching { am.setStreamVolume(AudioManager.STREAM_RING, original, 0) }
    }


    private fun applySpeakerphone(on: Boolean): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
            val wanted = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            val device = devices.firstOrNull { it.type == wanted } ?: return false
            val routed = runCatching { am.setCommunicationDevice(device) }.getOrDefault(false)
            // Keep the legacy flag in sync for dialers that still read it.
            runCatching { am.isSpeakerphoneOn = on }
            return routed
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
        val label = clean(args.optString("label"))
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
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

    private data class FoundCalendarEvent(
        val id: Long,
        val title: String,
        val begin: Long,
        val end: Long
    )

    /**
     * Add, modify or delete a calendar event from natural date/time text.
     * Adding uses the system insert screen (no calendar permission needed).
     * Modify and delete look the event up through the provider and therefore
     * need the calendar permission; deleting always asks first.
     */
    private fun calendarAction(args: JSONObject): Boolean {
        val action = clean(args.optString("action")).lowercase(Locale.US).ifBlank { "add" }
        val title = clean(args.optString("title"))
        if (title.isBlank()) {
            speak("I need the event title, sir.", force = true)
            return false
        }
        return when (action) {
            "add", "create", "schedule", "new" -> addCalendarEvent(args, title)
            "modify", "change", "move", "reschedule", "update", "rename", "edit" ->
                modifyCalendarEvent(args, title)
            "delete", "remove", "cancel", "erase", "trash", "drop" ->
                deleteCalendarEvent(args, title)
            else -> {
                speak("I can add, change or delete a calendar event, sir.", force = true)
                false
            }
        }
    }

    private fun addCalendarEvent(args: JSONObject, title: String): Boolean {
        val dateText = clean(args.optString("date_text"))
        val day = if (dateText.isBlank()) {
            (lastCalendarDate?.clone() as? java.util.Calendar) ?: midnightToday()
        } else {
            CalendarDates.resolve(dateText)
        }
        val timeText = clean(args.optString("time_text"))
        val parsedTime = if (timeText.isBlank()) null else LocalCommands.parseTime(timeText)
        val begin = day.clone() as java.util.Calendar
        if (parsedTime != null) {
            begin.set(java.util.Calendar.HOUR_OF_DAY, parsedTime.first)
            begin.set(java.util.Calendar.MINUTE, parsedTime.second)
        } else {
            val now = java.util.Calendar.getInstance()
            if (sameDay(begin, now)) {
                begin.timeInMillis = now.timeInMillis
                begin.add(java.util.Calendar.HOUR_OF_DAY, 1)
                begin.set(java.util.Calendar.MINUTE, 0)
            } else {
                begin.set(java.util.Calendar.HOUR_OF_DAY, 9)
                begin.set(java.util.Calendar.MINUTE, 0)
            }
        }
        begin.set(java.util.Calendar.SECOND, 0)
        begin.set(java.util.Calendar.MILLISECOND, 0)
        val duration = args.optInt("duration_minutes", 60).coerceIn(15, 1440)
        val end = begin.timeInMillis + duration * 60_000L

        val intent = Intent(Intent.ACTION_INSERT)
            .setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin.timeInMillis)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (!ok) {
            speak("I'm afraid I couldn't reach a calendar app, sir.", force = true)
            return false
        }
        lastCalendarDate = (begin.clone() as java.util.Calendar).apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val timeLabel = "%d:%02d".format(
            begin.get(java.util.Calendar.HOUR_OF_DAY),
            begin.get(java.util.Calendar.MINUTE)
        )
        speak(
            "I've opened your calendar for \"$title\", ${spokenDay(begin)} at $timeLabel, sir."
        )
        return true
    }

    private fun modifyCalendarEvent(args: JSONObject, title: String): Boolean {
        if (!hasPermission(Manifest.permission.READ_CALENDAR) ||
            !hasPermission(Manifest.permission.WRITE_CALENDAR)
        ) {
            speak(
                "I need calendar access to change an existing event, sir. " +
                    "Open July and allow calendar permission.",
                force = true
            )
            return false
        }
        val event = findCalendarEvent(title)
        if (event == null) {
            speak("I couldn't find an event called $title in your calendar, sir.", force = true)
            return false
        }
        val values = ContentValues()
        clean(args.optString("new_title")).takeIf { it.isNotBlank() }
            ?.let { values.put(CalendarContract.Events.TITLE, it) }
        val dateText = clean(args.optString("date_text"))
        val timeText = clean(args.optString("new_time")).ifBlank {
            clean(args.optString("time_text"))
        }
        if (dateText.isNotBlank() || timeText.isNotBlank()) {
            val begin = java.util.Calendar.getInstance().apply { timeInMillis = event.begin }
            if (dateText.isNotBlank()) {
                val resolved = CalendarDates.resolve(dateText)
                begin.set(
                    resolved.get(java.util.Calendar.YEAR),
                    resolved.get(java.util.Calendar.MONTH),
                    resolved.get(java.util.Calendar.DAY_OF_MONTH)
                )
            }
            if (timeText.isNotBlank()) {
                LocalCommands.parseTime(timeText)?.let { (hour, minute) ->
                    begin.set(java.util.Calendar.HOUR_OF_DAY, hour)
                    begin.set(java.util.Calendar.MINUTE, minute)
                    begin.set(java.util.Calendar.SECOND, 0)
                }
            }
            val duration = (event.end - event.begin).coerceAtLeast(15 * 60_000L)
            values.put(CalendarContract.Events.DTSTART, begin.timeInMillis)
            values.put(CalendarContract.Events.DTEND, begin.timeInMillis + duration)
            lastCalendarDate = (begin.clone() as java.util.Calendar).apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
        }
        if (values.size() == 0) {
            speak("What should I change about $title, sir?", force = true)
            return false
        }
        val updated = runCatching {
            contentResolver.update(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id),
                values,
                null,
                null
            )
        }.getOrDefault(0)
        return if (updated > 0) {
            speak("Updated $title in your calendar, sir.", force = true)
            true
        } else {
            speak("I couldn't update $title, sir.", force = true)
            false
        }
    }

    private fun deleteCalendarEvent(args: JSONObject, title: String): Boolean {
        if (!hasPermission(Manifest.permission.READ_CALENDAR) ||
            !hasPermission(Manifest.permission.WRITE_CALENDAR)
        ) {
            speak(
                "I need calendar access to delete an event, sir. " +
                    "Open July and allow calendar permission.",
                force = true
            )
            return false
        }
        val event = findCalendarEvent(title)
        if (event == null) {
            speak("I couldn't find an event called $title in your calendar, sir.", force = true)
            return false
        }
        pendingCalendarDelete = PendingCalendarDelete(event.id, event.title)
        startCalendarDeleteTimeout()
        setActivity("confirm")
        speak("Shall I delete \"${event.title}\" from your calendar, sir?", force = true)
        return true
    }

    private fun findCalendarEvent(title: String): FoundCalendarEvent? {
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND
        )
        val since = System.currentTimeMillis() - 24 * 60 * 60_000L
        val selection = "${CalendarContract.Events.TITLE} LIKE ? AND " +
            "${CalendarContract.Events.DTSTART} >= ? AND " +
            "${CalendarContract.Events.DELETED} = 0"
        val args = arrayOf("%$title%", since.toString())
        return runCatching {
            contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                args,
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { c ->
                if (!c.moveToFirst()) return@use null
                FoundCalendarEvent(
                    id = c.getLong(0),
                    title = c.getString(1) ?: title,
                    begin = c.getLong(2),
                    end = if (c.isNull(3)) c.getLong(2) + 60 * 60_000L else c.getLong(3)
                )
            }
        }.getOrNull()
    }

    private fun midnightToday(): java.util.Calendar =
        (java.util.Calendar.getInstance().clone() as java.util.Calendar).apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }

    private fun sameDay(a: java.util.Calendar, b: java.util.Calendar): Boolean =
        a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
            a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)

    private fun spokenDay(day: java.util.Calendar): String {
        val today = java.util.Calendar.getInstance()
        if (sameDay(day, today)) return "today"
        val tomorrow = (today.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_MONTH, 1)
        }
        if (sameDay(day, tomorrow)) return "tomorrow"
        return "%d/%d".format(
            day.get(java.util.Calendar.DAY_OF_MONTH),
            day.get(java.util.Calendar.MONTH) + 1
        )
    }

    // ------------------------------------------------------------------ maps & system

    private suspend fun navigateTo(args: JSONObject): Boolean {
        val destination = clean(args.optString("destination"))
        if (destination.isEmpty()) return false
        val origin = clean(args.optString("origin"))
        val svc = JulyAccessibilityService.instance
        if (svc == null) {
            speak("Please turn on the accessibility service first, sir.", force = true)
            return false
        }
        if (MapsAssistant.needsCurrentLocation(origin)) {
            val status = svc.locationStatus()
            val enabled = svc.deviceLocationEnabled()
            // Direct google.navigation launch needs only the system Location
            // toggle; July's own runtime permission is only needed for the
            // legacy lat/lng pre-fetch, so a missing permission must not block.
            if (!enabled) {
                pendingMaps = MapsAssistant.PendingNavigation(
                    destination = destination,
                    origin = "",
                    waitingForStart = false
                )
                DiagnosticLogger.action(
                    diag,
                    "maps_pending_saved",
                    destination,
                    true,
                    "reason=location_${status.name.lowercase(Locale.US)}; waiting for done"
                )
                DiagnosticLogger.action(
                    diag,
                    "maps_location_blocked",
                    destination,
                    false,
                    "status=${status.name.lowercase(Locale.US)} enabled=false; directions not started"
                )
                setActivity("confirm")
                speak(
                    MapsAssistant.locationOffSpeech(
                        destination,
                        permissionDenied = status == MapsAssistant.LocationStatus.PERMISSION_DENIED
                    ),
                    force = true
                )
                return false
            }
            return launchCurrentLocationNavigation(svc, destination, resume = false)
        }

        val mapPkg = "com.google.android.apps.maps"
        if (!openMapsSearch(destination)) {
            speak("I'm afraid I couldn't open a maps app, sir.", force = true)
            return false
        }
        svc.allowPackage(mapPkg)
        val step = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(mapPkg, 10_000)) {
                return@withContext JulyAccessibilityService.MapsStep.FAILED
            }
            svc.waitForScreenSettle(2_500)
            svc.mapsDirectionsBlocking(destination, origin)
        }
        return announceMapsStep(step, destination, origin)
    }

    /**
     * Launches Google Maps turn-by-turn navigation directly from the current
     * location. Maps resolves the device location itself, so July never has
     * to pre-fetch lat/lng or wait for a 5-second GPS fix first.
     */
    private suspend fun launchCurrentLocationNavigation(
        svc: JulyAccessibilityService,
        destination: String,
        resume: Boolean = false
    ): Boolean {
        val mapPkg = "com.google.android.apps.maps"
        val installed = isPackageInstalled(mapPkg)
        val navigationUri = MapsAssistant.navigationUri(destination)
        var intent = Intent(Intent.ACTION_VIEW, Uri.parse(navigationUri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (installed) intent = intent.setPackage(mapPkg)
        val launched = runCatching { startActivity(intent); true }.getOrDefault(false)
        DiagnosticLogger.action(
            diag,
            "maps_navigation_intent",
            destination,
            launched,
            "uri=$navigationUri pkg=${if (installed) mapPkg else "default"} resume=$resume"
        )
        if (!launched) {
            DiagnosticLogger.action(
                diag, "maps_navigation_launched", destination, false,
                "could not launch navigation intent"
            )
            speak("I'm afraid I couldn't start navigation to $destination, sir.", force = true)
            return false
        }
        svc.allowPackage(mapPkg)
        val outcome = withContext(Dispatchers.IO) {
            if (!svc.waitForPackage(mapPkg, 10_000)) return@withContext "no_maps"
            svc.waitForScreenSettle(2_200)
            if (MapsAssistant.isLocationOff(svc.screenTexts())) "location_off" else "ok"
        }
        if (outcome == "location_off") {
            pendingMaps = MapsAssistant.PendingNavigation(
                destination = destination,
                origin = "",
                waitingForStart = false
            )
            DiagnosticLogger.action(
                diag,
                "maps_pending_saved",
                destination,
                true,
                "reason=maps_location_dialog; waiting for done"
            )
            setActivity("confirm")
            speak(MapsAssistant.locationOffSpeech(destination), force = true)
            return false
        }
        if (outcome == "no_maps") {
            pendingMaps = null
            DiagnosticLogger.action(
                diag, "maps_navigation_launched", destination, false,
                "Maps package did not come to foreground"
            )
            speak(
                "I opened Maps but couldn't start directions to $destination, sir.",
                force = true
            )
            return false
        }
        pendingMaps = null
        DiagnosticLogger.action(
            diag,
            "maps_navigation_launched",
            destination,
            true,
            "uri=$navigationUri resume=$resume"
        )
        speak("Navigating to $destination, sir.", force = true)
        return true
    }

    /** Launches Maps on a place search so Directions is a separate tap. */
    private fun openMapsSearch(destination: String): Boolean {
        val encoded = URLEncoder.encode(destination, "UTF-8")
        val mapPkg = "com.google.android.apps.maps"
        val installed = isPackageInstalled(mapPkg)
        val uri = Uri.parse("geo:0,0?q=$encoded")
        var intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (installed) intent = intent.setPackage(mapPkg)
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    /** Reacts to a Maps step without ever claiming navigation when blocked. */
    private suspend fun announceMapsStep(
        step: JulyAccessibilityService.MapsStep,
        destination: String,
        origin: String = ""
    ): Boolean = when (step) {
        JulyAccessibilityService.MapsStep.READY -> {
            pendingMaps = null
            speak("Navigating to $destination, sir.")
            true
        }
        JulyAccessibilityService.MapsStep.LOCATION_OFF -> {
            pendingMaps = MapsAssistant.PendingNavigation(
                destination = destination,
                origin = origin,
                waitingForStart = false
            )
            DiagnosticLogger.action(
                diag,
                "maps_pending_saved",
                destination,
                true,
                "reason=maps_location_dialog; waiting for done"
            )
            setActivity("confirm")
            speak(MapsAssistant.locationOffSpeech(destination), force = true)
            false
        }
        JulyAccessibilityService.MapsStep.NEED_START -> {
            pendingMaps = MapsAssistant.PendingNavigation(
                destination = destination,
                origin = origin,
                waitingForStart = true
            )
            setActivity("confirm")
            speak("What is your starting point, sir?", force = true)
            false
        }
        JulyAccessibilityService.MapsStep.LOCATION_TIMEOUT -> {
            pendingMaps = MapsAssistant.PendingNavigation(
                destination = destination,
                origin = origin,
                waitingForStart = false
            )
            DiagnosticLogger.action(
                diag,
                "maps_pending_saved",
                destination,
                true,
                "reason=gps_timeout; waiting for location on and done"
            )
            DiagnosticLogger.action(
                diag,
                "maps_location_blocked",
                destination,
                false,
                "gps timeout; saved pending instead of aborting"
            )
            setActivity("confirm")
            speak(MapsAssistant.locationUnavailableSpeech(destination), force = true)
            false
        }
        JulyAccessibilityService.MapsStep.FAILED -> {
            pendingMaps = null
            speak(
                "I opened Maps but couldn't start directions to $destination, sir.",
                force = true
            )
            false
        }
    }

    /** Handles "done"/"on" after a Location-off prompt or a spoken start point. */
    private fun handleMapsFollowUp(pending: MapsAssistant.PendingNavigation, text: String): Boolean {
        val svc = JulyAccessibilityService.instance ?: return false
        if (!pending.waitingForStart) {
            val status = svc.locationStatus()
            val enabled = svc.deviceLocationEnabled()
            val effective = if (enabled) MapsAssistant.LocationStatus.ON else status
            val decision = MapsAssistant.resumeDecision(pending, text, effective)
            if (decision == MapsAssistant.ResumeDecision.NOT_RESUME) return false
            DiagnosticLogger.action(
                diag,
                "maps_resume_triggered",
                pending.destination,
                true,
                "decision=${decision.name} status=${effective.name.lowercase(Locale.US)} " +
                    "enabled=$enabled heard=${text.take(80)}"
            )
            if (decision == MapsAssistant.ResumeDecision.STAY_PAUSED) {
                pendingMaps = pending
                DiagnosticLogger.action(
                    diag,
                    "maps_pending_saved",
                    pending.destination,
                    true,
                    "reason=location_still_${effective.name.lowercase(Locale.US)}; kept pending"
                )
                setActivity("confirm")
                speak(MapsAssistant.locationStillOffSpeech(pending.destination), force = true)
                return true
            }
            scope.launch {
                // Re-check the real system state right before launching.
                if (!svc.deviceLocationEnabled()) {
                    val statusNow = svc.locationStatus()
                    pendingMaps = pending
                    DiagnosticLogger.action(
                        diag,
                        "maps_resume_triggered",
                        pending.destination,
                        false,
                        "recheck status=${statusNow.name.lowercase(Locale.US)}; staying paused"
                    )
                    setActivity("confirm")
                    speak(
                        MapsAssistant.locationStillOffSpeech(pending.destination),
                        force = true
                    )
                    return@launch
                }
                if (MapsAssistant.needsCurrentLocation(pending.origin)) {
                    launchCurrentLocationNavigation(
                        svc,
                        pending.destination,
                        resume = true
                    )
                } else {
                    if (!openMapsSearch(pending.destination)) {
                        speak("I couldn't reopen Maps, sir.", force = true)
                        return@launch
                    }
                    val step = withContext(Dispatchers.IO) {
                        if (!svc.waitForPackage("com.google.android.apps.maps", 10_000)) {
                            return@withContext JulyAccessibilityService.MapsStep.FAILED
                        }
                        svc.waitForScreenSettle(2_000)
                        svc.mapsDirectionsBlocking(pending.destination, pending.origin)
                    }
                    announceMapsStep(step, pending.destination, pending.origin)
                }
            }
            return true
        }

        val start = MapsAssistant.cleanStartPoint(text)
        if (start.isBlank()) return false
        scope.launch {
            val step = withContext(Dispatchers.IO) {
                svc.mapsFillStartAndDirectionsBlocking(start)
            }
            when (step) {
                JulyAccessibilityService.MapsStep.READY -> {
                    pendingMaps = null
                    speak("Navigating from $start to ${pending.destination}, sir.")
                }
                JulyAccessibilityService.MapsStep.LOCATION_OFF -> {
                    pendingMaps = MapsAssistant.PendingNavigation(
                        destination = pending.destination,
                        waitingForStart = false,
                        origin = pending.origin
                    )
                    DiagnosticLogger.action(
                        diag,
                        "maps_pending_saved",
                        pending.destination,
                        true,
                        "reason=location_off_after_start; waiting for done"
                    )
                    speak(MapsAssistant.locationOffSpeech(pending.destination), force = true)
                }
                else -> {
                    pendingMaps = null
                    speak(
                        "I couldn't set the starting point to $start, sir.",
                        force = true
                    )
                }
            }
        }
        return true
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

    private var lastAppMatches: List<PackageResolver.Launchable> = emptyList()

    /** Every launchable app, used by the Gallery → Albums → Photos resolver. */
    private fun installedLauncherApps(): List<PackageResolver.Launchable> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching { packageManager.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
            .mapNotNull { info ->
                val label = runCatching {
                    info.loadLabel(packageManager).toString().trim()
                }.getOrDefault("")
                if (label.isEmpty()) null
                else PackageResolver.Launchable(label, info.activityInfo.packageName)
            }
            .filterNot {
                ActionPolicy.isSensitivePackage(it.packageName) ||
                    ActionPolicy.isSensitiveAppName(it.label)
            }
            .distinctBy { it.packageName }
    }

    private fun resolveApp(query: String): Pair<String, String>? {
        var q = query.lowercase().trim()
        for (prefix in listOf("go to ", "open ", "launch ", "start ", "the ")) {
            if (q.startsWith(prefix)) q = q.removePrefix(prefix).trim()
        }
        // "open the clock app and go to alarms" -> the Clock app.
        if (q.contains("clock") || q.contains("alarm")) q = "clock"
        lastAppMatches = emptyList()
        ALLOWED_APPS[q]?.let { pkg ->
            if (isPackageInstalled(pkg)) {
                val label = runCatching {
                    packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(pkg, 0)
                    ).toString()
                }.getOrDefault(query)
                return pkg to label
            }
        }
        // The pure resolver reports every distinct app with the same label
        // ("Gallery", "Notes", "Recorder") so we never guess between them.
        val matches = PackageResolver.findMatchingLauncherApps(this, q)
        lastAppMatches = matches
        return matches.firstOrNull()?.let { it.packageName to it.label }
    }

    private fun openResolvedApp(
        app: PackageResolver.Launchable,
        announce: Boolean = false
    ): Boolean {
        val decision = ActionPolicy.classifyOpenApp(app.label, app.packageName)
        if (decision.risk == Risk.BLOCK) {
            speak(decision.reason, force = true)
            return false
        }
        if (!launchPackage(app.packageName)) {
            speak("I'm afraid I couldn't open ${app.label}, sir.")
            return false
        }
        JulyAccessibilityService.instance?.allowPackage(app.packageName)
        openedThisCommand = true
        lastOpenedPkg = app.packageName
        if (announce) speak("Opening ${app.label}, sir.")
        return true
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
        const val ACTION_PILL_SINGLE_TAP = "com.july.assistant.PILL_SINGLE_TAP"
        const val ACTION_PILL_DOUBLE_TAP = "com.july.assistant.PILL_DOUBLE_TAP"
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
        private const val SIM_CHOICE_TIMEOUT_MS = 15_000L
        private const val SIM_PICKER_DELAY_MS = 900L
        private const val GMAIL_COMPOSE_TIMEOUT_MS = 60_000L
        private const val CALL_LISTEN_WINDOW_MS = 30_000L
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

        private const val GMAIL_PACKAGE = "com.google.android.gm"
        private val AI_APP_PACKAGES = setOf(
            "com.openai.chatgpt",
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.bard",
            "com.google.android.apps.bard.debug",
            "com.anthropic.claude",
            "com.perplexity.ai",
            "com.microsoft.copilot"
        )
        private const val DRIVE_PACKAGE = "com.google.android.apps.docs"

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

        private val WAKE = Regex("\\b(july|julie|julia|jully|joly|juli)\\b|ஜூலை|ஜூலி")

        private val COMMAND_START = Regex(
            "^\\s*(open|click|tap|type|send|text|sms|call|message|search|play|read|answer|decline|go|scroll|set|pause|stop|next|previous|navigate|add|remind|turn|torch|whatsapp)\\b"
        )

        private val REPEAT_COMMAND = Regex(
            "\\b(again|do that again|repeat that|same thing|once more)\\b",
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
            "facebook" to SocialAppAssistant.FACEBOOK,
            "instagram" to SocialAppAssistant.INSTAGRAM,
            "insta" to SocialAppAssistant.INSTAGRAM,
            "messenger" to SocialAppAssistant.MESSENGER,
            "google" to BrowserAssistant.GOOGLE,
            "google app" to BrowserAssistant.GOOGLE,
            "play store" to PlayStoreAssistant.PACKAGE,
            "google play store" to PlayStoreAssistant.PACKAGE,
            "google play" to PlayStoreAssistant.PACKAGE,
            "swiggy" to FoodOrderingAssistant.SWIGGY,
            "zomato" to FoodOrderingAssistant.ZOMATO,
            "camera" to "com.sec.android.app.camera",
            "settings" to "com.android.settings"
        )

        private val CAMERA_PACKAGES = listOf(
            "com.sec.android.app.camera",
            "com.google.android.GoogleCamera",
            "com.android.camera",
            "com.android.camera2",
            "com.oneplus.camera",
            "com.oplus.camera",
            "com.coloros.camera",
            "com.miui.camera",
            "com.vivo.camera",
            "com.transsion.camera",
            "org.codeaurora.snapcam"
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
