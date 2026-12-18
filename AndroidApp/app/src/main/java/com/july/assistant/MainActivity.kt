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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.july.assistant.ui.ChatsScreen
import com.july.assistant.ui.HomeScreen
import com.july.assistant.ui.PeopleScreen
import com.july.assistant.ui.SettingsScreen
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
        MyPeople.init(this)
        ApiKeys.init(this)
        Profiles.init(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            JulyAssistantTheme {
                JulyRoot(
                    accessibilityEnabled = accessibilityEnabled.collectAsState().value,
                    notificationAccess = notificationAccess.collectAsState().value,
                    onStart = { ensurePermissionsAndStart() },
                    onStop = { stopService(Intent(this, AssistantService::class.java)) },
                    onInterrupt = {
                        startService(
                            Intent(this, AssistantService::class.java)
                                .setAction(AssistantService.ACTION_INTERRUPT)
                        )
                    },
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
                    },
                    onShare = { text -> shareText(this, text) }
                )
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
        if (!granted(Manifest.permission.READ_CALENDAR)) {
            needed += Manifest.permission.READ_CALENDAR
        }
        if (!granted(Manifest.permission.WRITE_CALENDAR)) {
            needed += Manifest.permission.WRITE_CALENDAR
        }
        if (!granted(Manifest.permission.CAMERA)) needed += Manifest.permission.CAMERA
        if (!granted(Manifest.permission.CALL_PHONE)) needed += Manifest.permission.CALL_PHONE
        if (!granted(Manifest.permission.READ_PHONE_STATE)) {
            needed += Manifest.permission.READ_PHONE_STATE
        }
        if (!granted(Manifest.permission.READ_CALL_LOG)) {
            needed += Manifest.permission.READ_CALL_LOG
        }
        if (Build.VERSION.SDK_INT >= 26 &&
            !granted(Manifest.permission.ANSWER_PHONE_CALLS)
        ) needed += Manifest.permission.ANSWER_PHONE_CALLS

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

private enum class Tab(val label: String, val glyph: String) {
    HOME("Home", "◉"),
    CHATS("Chats", "▤"),
    PEOPLE("People", "☺"),
    SETTINGS("Settings", "⚙")
}

@Composable
private fun JulyRoot(
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onInterrupt: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onAllowSms: () -> Unit,
    onShare: (String) -> Unit
) {
    var tabIndex by rememberSaveable { mutableStateOf(0) }
    val tab = Tab.entries[tabIndex]
    val running by AssistantState.serviceRunning.collectAsState()
    val modelsReady by AssistantState.modelsReady.collectAsState()
    val settings by AppSettings.state.collectAsState()
    var showIntro by rememberSaveable { mutableStateOf(!settings.onboarded) }

    if (showIntro) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Welcome to July", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "July listens through a visible microphone notification and does what you " +
                        "ask: open apps, send messages, make calls, fill forms and control the " +
                        "phone.\n\n" +
                        "It needs Accessibility to tap and type. It never enters passwords, " +
                        "PINs, OTPs or card details, and never touches payment or banking apps.\n\n" +
                        "Only the recognised command text leaves the phone, and only when the " +
                        "cloud brain is on. Profiles, contacts and history stay on this phone.",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                Button(onClick = {
                    AppSettings.update { it.copy(onboarded = true) }
                    showIntro = false
                }) { Text("Got it") }
            }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                Tab.entries.forEachIndexed { index, item ->
                    NavigationBarItem(
                        selected = tabIndex == index,
                        onClick = { tabIndex = index },
                        icon = {
                            Text(
                                item.glyph,
                                fontSize = 18.sp,
                                color = if (tabIndex == index) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        label = {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (tabIndex == index) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    )
                }
            }
        }
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when (tab) {
            Tab.HOME -> HomeScreen(
                modifier = modifier,
                running = running,
                modelsReady = modelsReady,
                accessibilityEnabled = accessibilityEnabled,
                notificationAccess = notificationAccess,
                onStart = onStart,
                onStop = onStop,
                onInterrupt = onInterrupt,
                onOpenChats = { tabIndex = Tab.CHATS.ordinal },
                onOpenSettings = { tabIndex = Tab.SETTINGS.ordinal }
            )
            Tab.CHATS -> ChatsScreen(modifier = modifier, onShare = onShare)
            Tab.PEOPLE -> PeopleScreen(modifier = modifier)
            Tab.SETTINGS -> SettingsScreen(
                modifier = modifier,
                accessibilityEnabled = accessibilityEnabled,
                notificationAccess = notificationAccess,
                running = running,
                onOpenAccessibility = onOpenAccessibility,
                onOpenNotificationAccess = onOpenNotificationAccess,
                onAllowSms = onAllowSms,
                onStart = onStart,
                onStop = onStop,
                onShare = onShare
            )
        }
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
