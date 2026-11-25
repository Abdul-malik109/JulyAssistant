package com.july.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.july.assistant.ui.theme.JulyAssistantTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private val accessibilityEnabled = MutableStateFlow(false)
    private val notificationAccess = MutableStateFlow(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasMic()) {
            startAssistant()
        } else {
            Toast.makeText(this, "Microphone permission is required.", Toast.LENGTH_LONG).show()
        }
    }

    /** SMS is optional; July only asks for it when the user taps the card. */
    private val smsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (it.values.any { granted -> granted }) {
            Toast.makeText(this, "SMS tools enabled.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppSettings.init(this)
        AuditLog.init(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            JulyAssistantTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Home(
                        modifier = Modifier.padding(innerPadding),
                        accessibilityEnabled = accessibilityEnabled.collectAsState().value,
                        notificationAccess = notificationAccess.collectAsState().value,
                        onStart = { ensurePermissionsAndStart() },
                        onStop = { stopService(Intent(this, AssistantService::class.java)) },
                        onOpenAccessibility = {
                            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onOpenNotificationAccess = {
                            startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        onAllowSms = {
                            smsLauncher.launch(
                                arrayOf(
                                    Manifest.permission.SEND_SMS,
                                    Manifest.permission.READ_SMS
                                )
                            )
                        }
                    )
                }
            }
        }
        ensurePermissionsAndStart()
    }

    override fun onResume() {
        super.onResume()
        accessibilityEnabled.value = isAccessibilityEnabled()
        notificationAccess.value = JulyNotificationListener.isEnabled(this)
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(
        this, permission
    ) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (!hasMic()) needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) needed += Manifest.permission.POST_NOTIFICATIONS
        if (!granted(Manifest.permission.READ_CONTACTS)) needed += Manifest.permission.READ_CONTACTS
        if (!granted(Manifest.permission.CALL_PHONE)) needed += Manifest.permission.CALL_PHONE

        if (needed.isEmpty()) startAssistant() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun startAssistant() {
        ContextCompat.startForegroundService(
            this, Intent(this, AssistantService::class.java)
        )
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(AccessibilityManager::class.java) ?: return false
        return manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { it.resolveInfo.serviceInfo.packageName == packageName }
    }
}

@Composable
private fun Home(
    modifier: Modifier = Modifier,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onAllowSms: () -> Unit
) {
    val running by AssistantState.serviceRunning.collectAsState()
    val modelsReady by AssistantState.modelsReady.collectAsState()
    val connected by AssistantState.accessibilityConnected.collectAsState()
    val heard by AssistantState.lastHeard.collectAsState()
    val action by AssistantState.lastAction.collectAsState()
    val status by AssistantState.status.collectAsState()
    val hearing by AssistantState.hearing.collectAsState()
    val ttsWarning by AssistantState.ttsWarning.collectAsState()
    val ttsVoice by AssistantState.ttsVoice.collectAsState()
    val error by AssistantState.error.collectAsState()
    val settings by AppSettings.state.collectAsState()
    val log by AuditLog.entries.collectAsState()
    val financeApps by FinanceWatch.apps.collectAsState()
    val context = LocalContext.current
    var crashText by remember { mutableStateOf(CrashLog.read(context)) }
    var keyInput by remember { mutableStateOf("") }
    var wakeInput by remember { mutableStateOf(settings.customWakePhrase) }
    var keyMessage by remember { mutableStateOf("") }
    val hasGroqKey = remember(keyMessage, settings.cloudEnabled) { GroqKey.hasAny() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "July Assistant",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            "Voice control for your phone, with hard blocks on payments, passwords and OTPs.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!settings.onboarded) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Before you start", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "July listens through a visible microphone notification and does what " +
                            "you ask: open apps, send messages, set alarms, make calls. It needs " +
                            "the Accessibility permission to tap and type for you.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "July never enters passwords, PINs, OTPs or card details, and never opens " +
                            "or touches payment and banking apps. Everything it hears, says and " +
                            "does stays on this phone; only the recognised command text goes to " +
                            "Groq, and only if you leave the cloud brain on.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = { AppSettings.update { it.copy(onboarded = true) } }) {
                        Text("Got it")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusChip(if (running) "Service on" else "Service off", running)
            StatusChip(if (modelsReady) "Model ready" else "Model loading", modelsReady)
            StatusChip(
                if (connected || accessibilityEnabled) "Accessibility on" else "Accessibility off",
                connected || accessibilityEnabled
            )
            if (hearing) StatusChip("Hearing you…", true)
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Status", style = MaterialTheme.typography.titleMedium)
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (heard.isNotBlank()) {
                    Text(
                        "Heard: \"$heard\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (action.isNotBlank()) {
                    Text(
                        "Last action: $action",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (error != null) {
                    Text(
                        error ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(onClick = onStart, modifier = Modifier.weight(1f), enabled = !running) {
                Text("Start listening")
            }
            OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f), enabled = running) {
                Text("Stop")
            }
        }

        var peopleText by remember { mutableStateOf(MyPeople.raw()) }
        var peopleSaved by remember { mutableStateOf(false) }
        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("My people", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Teach July how you say your friends' names. The left side is how the " +
                        "contact is saved; the right side is every name you might speak.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = peopleText,
                    onValueChange = {
                        peopleText = it
                        peopleSaved = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    placeholder = { Text(MyPeople.HELP, style = MaterialTheme.typography.bodySmall) }
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = {
                        MyPeople.save(peopleText)
                        peopleSaved = true
                    }) { Text("Save people") }
                    if (peopleSaved) {
                        Text(
                            "Saved",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Text(
                    MyPeople.HELP,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("Brain & behaviour", style = MaterialTheme.typography.titleMedium)
                SwitchRow(
                    title = "Use Groq cloud brain",
                    subtitle = "Faster intent detection. Only recognised command text is sent, never mic audio or screen content.",
                    checked = settings.cloudEnabled,
                    onChange = { on -> AppSettings.update { it.copy(cloudEnabled = on) } }
                )
                SwitchRow(
                    title = "Require \"Hey July\"",
                    subtitle = "When off, every sentence is treated as a command.",
                    checked = settings.wakeWordRequired,
                    onChange = { on -> AppSettings.update { it.copy(wakeWordRequired = on) } }
                )
                Text(
                    "Wake phrase",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = wakeInput,
                        onValueChange = { wakeInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("hey july", style = MaterialTheme.typography.bodySmall) }
                    )
                    Button(
                        onClick = {
                            AppSettings.update {
                                it.copy(customWakePhrase = wakeInput.trim().ifEmpty { "hey july" })
                            }
                        }
                    ) { Text("Save") }
                }
                Text(
                    "The last word is the name July listens for (for example \"hey jarvis\" wakes on \"jarvis\").",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SwitchRow(
                    title = "Allow phone calls",
                    subtitle = "July still asks before dialling or answering.",
                    checked = settings.allowCalls,
                    onChange = { on -> AppSettings.update { it.copy(allowCalls = on) } }
                )
                SwitchRow(
                    title = "Speak replies",
                    subtitle = "Turn off for silent confirmations and actions.",
                    checked = settings.speakReplies,
                    onChange = { on -> AppSettings.update { it.copy(speakReplies = on) } }
                )
                SwitchRow(
                    title = "Brief answers",
                    subtitle = "Cuts long spoken answers to the first sentence or two, Jarvis style.",
                    checked = settings.briefReplies,
                    onChange = { on -> AppSettings.update { it.copy(briefReplies = on) } }
                )
                SwitchRow(
                    title = "Dry run",
                    subtitle = "July says what it would do, but never touches the phone.",
                    checked = settings.dryRun,
                    onChange = { on -> AppSettings.update { it.copy(dryRun = on) } }
                )
                SwitchRow(
                    title = "Listen only while the screen is on",
                    subtitle = "Saves battery: the microphone pauses when the phone is in your pocket.",
                    checked = settings.listenOnlyScreenOn,
                    onChange = { on -> AppSettings.update { it.copy(listenOnlyScreenOn = on) } }
                )
                SwitchRow(
                    title = "Natural female voice",
                    subtitle = "Uses the best Indian English voice installed, including Google's network voices when online.",
                    checked = settings.naturalVoice,
                    onChange = { on -> AppSettings.update { it.copy(naturalVoice = on) } }
                )
                SwitchRow(
                    title = "Phone speech recognition",
                    subtitle = "Better with Indian accents and Tamil; may use the phone's online speech service. Falls back to July's offline model.",
                    checked = settings.useSystemSpeech,
                    onChange = { on -> AppSettings.update { it.copy(useSystemSpeech = on) } }
                )
                Text(
                    "Speech language",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "en-IN" to "English",
                        "ta-IN" to "Tamil",
                        "auto" to "English + Tamil"
                    ).forEach { (code, label) ->
                        if (settings.speechLanguage == code) {
                            Button(onClick = { AppSettings.update { it.copy(speechLanguage = code) } }) {
                                Text(label, style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { AppSettings.update { it.copy(speechLanguage = code) } }
                            ) {
                                Text(label, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Text(
                    "Tamil commands need the Groq key (or the phone's own Tamil speech " +
                        "service). Tamil replies also need Tamil voice data installed in " +
                        "Speech Services by Google.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (settings.speechLanguage == "ta-IN" &&
                    (!settings.cloudEnabled || !hasGroqKey)
                ) {
                    Text(
                        "Tamil is selected but the cloud brain is off or has no Groq key, " +
                            "so July can only understand English on-device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { testVoice(context, "en") }) {
                        Text("English voice", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(onClick = { testVoice(context, "ta") }) {
                        Text("Tamil voice", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(
                    "Tap a voice button again to hear the next installed voice. " +
                        "The last one you hear is saved. July prefers female voices automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (ttsVoice.isNotBlank()) {
                    Text(
                        "Voice: $ttsVoice",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
                ttsWarning?.let { warning ->
                    Text(
                        warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                val scope = rememberCoroutineScope()
                val groqStatus by GroqHealth.status.collectAsState()
                val groqDetail by GroqHealth.detail.collectAsState()
                Text(
                    "Groq key (${GroqKey.source()})",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text("gsk_…", style = MaterialTheme.typography.bodySmall) }
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = {
                        if (keyInput.isBlank()) {
                            keyMessage = "Paste a key first."
                        } else if (GroqKey.save(keyInput)) {
                            keyInput = ""
                            keyMessage = "Key saved on this phone."
                            GroqHealth.status.value = GroqHealth.Status.UNKNOWN
                            GroqHealth.detail.value = ""
                        } else {
                            keyMessage = "Could not save the key."
                        }
                    }) { Text("Save key") }
                    OutlinedButton(onClick = {
                        GroqKey.clear()
                        keyMessage = "Stored key forgotten."
                        GroqHealth.status.value = GroqHealth.Status.UNKNOWN
                        GroqHealth.detail.value = ""
                    }) { Text("Forget key") }
                }
                if (keyMessage.isNotBlank()) {
                    Text(
                        keyMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { GroqHealth.check(scope, context) },
                        enabled = groqStatus != GroqHealth.Status.CHECKING
                    ) {
                        Text(
                            when (groqStatus) {
                                GroqHealth.Status.CHECKING -> "Checking…"
                                else -> "Test Groq"
                            }
                        )
                    }
                    Text(
                        when (groqStatus) {
                            GroqHealth.Status.UNKNOWN ->
                                if (!GroqKey.hasAny()) "No key configured"
                                else "Not tested yet"
                            GroqHealth.Status.OK -> "Connection OK"
                            GroqHealth.Status.NO_KEY -> "No key configured"
                            GroqHealth.Status.AUTH_ERROR -> "Key rejected"
                            GroqHealth.Status.RATE_LIMITED -> "Rate limited"
                            GroqHealth.Status.NETWORK_ERROR -> "Network problem"
                            GroqHealth.Status.CHECKING -> "Checking…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = when (groqStatus) {
                            GroqHealth.Status.OK -> MaterialTheme.colorScheme.primary
                            GroqHealth.Status.AUTH_ERROR,
                            GroqHealth.Status.NO_KEY,
                            GroqHealth.Status.NETWORK_ERROR -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                if (groqDetail.isNotBlank()) {
                    Text(
                        groqDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Accessibility", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (connected || accessibilityEnabled) {
                        "Accessibility is on. July can tap and type in apps you open, but never in payment or banking apps."
                    } else {
                        "July needs the accessibility service to tap, type and read the screen. Turn it on, then come back here."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onOpenAccessibility) {
                    Text(
                        if (connected || accessibilityEnabled) "Accessibility settings"
                        else "Open accessibility settings"
                    )
                }
                Text(
                    "Protected apps: ${ProtectedApps.count()} extra rules loaded, plus July's built-in " +
                        "banking and payment blocks. July refuses those apps, PIN/OTP screens and " +
                        "payment buttons even if you ask.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Messages, calendar and maps", style = MaterialTheme.typography.titleMedium)
                Text(
                    "July can send and read SMS, add calendar events and start maps navigation. " +
                        "Sending a text always asks first; one-time codes and bank messages are " +
                        "never read aloud.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val smsReady = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.SEND_SMS
                ) == PackageManager.PERMISSION_GRANTED
                if (!smsReady) {
                    Button(onClick = onAllowSms) { Text("Allow SMS tools") }
                } else {
                    Text(
                        "SMS permission is on.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Notifications (optional)", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (notificationAccess) {
                        "Notification access is on. July can read recent notifications aloud, but skips " +
                            "codes, passwords, OTPs and banking alerts automatically."
                    } else {
                        "Allow notification access so July can read new notifications on request. " +
                            "This is optional and never sends anything off the phone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onOpenNotificationAccess) {
                    Text(
                        if (notificationAccess) "Notification access settings"
                        else "Open notification access settings"
                    )
                }
            }
        }

        if (financeApps.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Finance apps not protected yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "These look like money apps but are not in July's block list. July still " +
                            "refuses PINs, OTPs and payment buttons, but you can add the package " +
                            "name to protected_packages.txt to block the whole app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    financeApps.take(8).forEach { app ->
                        Text(
                            "${app.label}  (${app.packageName})",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        if (crashText.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Last crash", style = MaterialTheme.typography.titleMedium)
                    Text(
                        crashText.lineSequence().take(10).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            shareText(context, crashText)
                        }) { Text("Share") }
                        TextButton(onClick = {
                            CrashLog.clear(context)
                            crashText = ""
                        }) { Text("Clear") }
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("What you can say", style = MaterialTheme.typography.titleMedium)
                listOf(
                    "\"Open WhatsApp\"",
                    "\"Message Krishna on WhatsApp saying I will be late\"",
                    "\"Text Krishna saying I am on my way\"",
                    "\"Go to WhatsApp then click Krishna then send him I am late\"",
                    "\"Call Amma\"",
                    "\"Answer the call\"",
                    "\"Set an alarm for 7:30\"",
                    "\"Set a timer for 10 minutes\"",
                    "\"Add a meeting to my calendar at 4 pm\"",
                    "\"Navigate to the nearest petrol pump\"",
                    "\"Turn on the torch\"",
                    "\"Turn on Do Not Disturb\"",
                    "\"Pause the music\"",
                    "\"Set volume to 40 percent\"",
                    "\"Read my notifications\"",
                    "\"Read my messages\"",
                    "\"Search YouTube for lo-fi beats\"",
                    "\"Read the screen\"",
                    "\"Do that again\"",
                    "\"Stop\""
                ).forEach {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Text(
                    "Anything that sends a message or places a call asks for a spoken yes or no. " +
                        "The confirmation also appears as Yes/No buttons on the notification.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val conversation = log.filter { it.kind == "heard" || it.kind == "july" }
        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Conversation", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(onClick = {
                            shareText(context, AuditLog.exportText())
                        }) { Text("Share") }
                        TextButton(onClick = { AuditLog.clear() }) { Text("Clear") }
                    }
                }
                Text(
                    "Saved automatically on this phone. Nothing is uploaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (conversation.isEmpty()) {
                    Text(
                        "Nothing yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    conversation.takeLast(16).reversed().forEach { entry ->
                        Text(
                            (if (entry.kind == "heard") "You: " else "July: ") + entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Activity", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(onClick = {
                            shareText(context, AuditLog.exportText())
                        }) { Text("Share") }
                        TextButton(onClick = { AuditLog.clear() }) { Text("Clear") }
                    }
                }
                if (log.isEmpty()) {
                    Text(
                        "Nothing yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    log.takeLast(12).reversed().forEach { entry ->
                        Text(
                            AuditLog.format(entry),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        Text(
            "July runs a foreground microphone service. Say \"stop\" or use the notification button to stop it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatusChip(label: String, on: Boolean) {
    Surface(
        color = if (on) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Manual export through the system share sheet; nothing is uploaded by July. */
private fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
    runCatching {
        context.startActivity(Intent.createChooser(send, "Share July history"))
    }
}

/** Asks the service to save the next installed voice and speak a sample. */
private fun testVoice(context: Context, lang: String) {
    runCatching {
        context.startService(
            Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_TEST_VOICE)
                .putExtra(AssistantService.EXTRA_VOICE_LANG, lang)
        )
    }
}
