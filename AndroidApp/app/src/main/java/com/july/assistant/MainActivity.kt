package com.july.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
    onOpenNotificationAccess: () -> Unit
) {
    val running by AssistantState.serviceRunning.collectAsState()
    val modelsReady by AssistantState.modelsReady.collectAsState()
    val connected by AssistantState.accessibilityConnected.collectAsState()
    val heard by AssistantState.lastHeard.collectAsState()
    val action by AssistantState.lastAction.collectAsState()
    val status by AssistantState.status.collectAsState()
    val error by AssistantState.error.collectAsState()
    val settings by AppSettings.state.collectAsState()
    val log by AuditLog.entries.collectAsState()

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

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusChip(if (running) "Service on" else "Service off", running)
            StatusChip(if (modelsReady) "Model ready" else "Model loading", modelsReady)
            StatusChip(
                if (connected || accessibilityEnabled) "Accessibility on" else "Accessibility off",
                connected || accessibilityEnabled
            )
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
                        "auto" to "Both"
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

                val scope = rememberCoroutineScope()
                val groqStatus by GroqHealth.status.collectAsState()
                val groqDetail by GroqHealth.detail.collectAsState()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { GroqHealth.check(scope) },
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
                                if (BuildConfig.GROQ_API_KEY.isEmpty()) "No key configured"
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

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("What you can say", style = MaterialTheme.typography.titleMedium)
                listOf(
                    "\"Open WhatsApp\"",
                    "\"Message Krishna on WhatsApp saying I will be late\"",
                    "\"Go to WhatsApp then click Krishna then send him I am late\"",
                    "\"Call Amma\"",
                    "\"Answer the call\"",
                    "\"Set an alarm for 7:30\"",
                    "\"Set a timer for 10 minutes\"",
                    "\"Pause the music\"",
                    "\"Set volume to 40 percent\"",
                    "\"Read my notifications\"",
                    "\"Search YouTube for lo-fi beats\"",
                    "\"Read the screen\"",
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
                    TextButton(onClick = { AuditLog.clear() }) { Text("Clear") }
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
                    TextButton(onClick = { AuditLog.clear() }) { Text("Clear") }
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
) {
    Row(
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
