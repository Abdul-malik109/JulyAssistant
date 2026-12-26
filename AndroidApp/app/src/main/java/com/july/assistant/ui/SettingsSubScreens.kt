package com.july.assistant.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch
import com.july.assistant.ActionPolicy
import com.july.assistant.ApiKeys
import com.july.assistant.AppSettings
import com.july.assistant.AssistantService
import com.july.assistant.Brain
import com.july.assistant.BuildConfig
import com.july.assistant.GroqStt
import com.july.assistant.ProtectedApps
import com.july.assistant.VoiceOutput
import com.july.assistant.ui.theme.CrimsonSoft
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary

@Composable
fun VisionSafetyPage(modifier: Modifier, onBack: () -> Unit) {
    SettingsSubPage(
        modifier = modifier,
        title = "Vision & Safety",
        subtitle = "Visual co-processor settings and the protections that always apply.",
        onBack = onBack
    ) {
        item { JevSlotCard() }
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LineIcon(JulyIcon.Shield, tint = Sage, modifier = Modifier.size(18.dp))
                    Text(
                        "ActionPolicy protection",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                }
                BulletLine("Banking, UPI, payment, wallet and brokerage apps are blocked.")
                BulletLine("Passwords, PINs, OTPs and card screens are always refused.")
                BulletLine("Screen capture and pick_best_on_screen refuse sensitive screens.")
                BulletLine("Jev never overrides ActionPolicy; it is only an extra check.")
                SoftDivider()
                InfoRow("Protected app rules", ProtectedApps.count().toString())
                InfoRow(
                    "Sensitive screen capture",
                    if (ActionPolicy.canCaptureScreen("com.whatsapp", emptyList()))
                        "Allowed outside sensitive screens"
                    else "Blocked"
                )
            }
        }
    }
}

@Composable
fun VoiceSpeechPage(
    modifier: Modifier,
    onBack: () -> Unit,
    onOpenVoiceLibrary: () -> Unit = {}
) {
    val settings by AppSettings.state.collectAsState()
    val context = LocalContext.current
    val dlState by com.july.assistant.ModelDownloadManager.state.collectAsState()
    val voiceStore = remember(context) { com.july.assistant.VoiceProfileStore.init(context) }
    val activeVoiceId by voiceStore.activeVoiceId.collectAsState()
    val activeVoiceName = voiceStore.profiles.collectAsState().value
        .firstOrNull { it.id == activeVoiceId }?.name ?: "None selected"
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var sherpaInstalled by remember {
        mutableStateOf(com.july.assistant.ModelDownloadManager.isSherpaTtsDownloaded(context))
    }

    SettingsSubPage(
        modifier = modifier,
        title = "Voice & Speech",
        subtitle = "Zero OS fallbacks: Moonshine/Groq STT and Sherpa-ONNX/Cloud TTS.",
        onBack = onBack
    ) {
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Speech recognition (STT)",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                ChoiceChips(
                    options = listOf(
                        "moonshine" to "Offline English (Moonshine)",
                        "groq" to "Multilingual / Tamil (Groq)"
                    ),
                    selected = if (settings.sttProvider == "moonshine") "moonshine" else "groq",
                    onSelect = { provider ->
                        AppSettings.update { it.copy(sttProvider = provider) }
                        GroqStt.reset()
                    }
                )
                if (settings.sttProvider == "moonshine") {
                    SectionLabel("Moonshine model")
                    ChoiceChips(
                        options = listOf(
                            "tiny-streaming" to "tiny-streaming (34M)",
                            "small-streaming" to "small-streaming (123M)"
                        ),
                        selected = settings.moonshineArch,
                        onSelect = { arch -> AppSettings.update { it.copy(moonshineArch = arch) } }
                    )
                    val moonshineArch = settings.moonshineArch
                    val moonshinePackId = "moonshine-$moonshineArch"
                    var moonshineReady by remember(moonshineArch) {
                        mutableStateOf(
                            com.july.assistant.ModelDownloadManager.isMoonshineDownloaded(context, moonshineArch)
                        )
                    }
                    InfoRow(
                        "Pack size",
                        "~${com.july.assistant.ModelDownloadManager.moonshinePackSizeMb(moonshineArch)} MB"
                    )
                    Text(
                        if (moonshineReady) {
                            "Offline · $moonshineArch verified & ready in app-private storage."
                        } else {
                            "Not downloaded yet. Download into files/models/moonshine/$moonshineArch/."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (moonshineReady) Sage else TextMuted
                    )
                    if (dlState.activeId == moonshinePackId) {
                        Text(
                            "${dlState.message} (${(dlState.progress * 100).toInt()}%)",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = Sage
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!moonshineReady) {
                            GlassButton(
                                text = if (dlState.activeId == moonshinePackId) "Cancel" else "Download $moonshineArch",
                                onClick = {
                                    if (dlState.activeId == moonshinePackId) {
                                        com.july.assistant.ModelDownloadManager.cancel()
                                    } else {
                                        scope.launch {
                                            val res = com.july.assistant.ModelDownloadManager.downloadPack(
                                                context = context,
                                                packId = moonshinePackId,
                                                targetDir = com.july.assistant.ModelDownloadManager.moonshineArchDir(context, moonshineArch),
                                                specs = com.july.assistant.ModelDownloadManager.moonshineSpecs(moonshineArch)
                                            )
                                            moonshineReady = res.isSuccess ||
                                                com.july.assistant.ModelDownloadManager.isMoonshineDownloaded(context, moonshineArch)
                                        }
                                    }
                                }
                            )
                        } else {
                            GlassButton(
                                text = "Delete $moonshineArch",
                                primary = false,
                                danger = true,
                                onClick = {
                                    com.july.assistant.ModelDownloadManager.deleteMoonshine(context, moonshineArch)
                                    moonshineReady = false
                                }
                            )
                        }
                    }
                } else {
                    Text(
                        GroqStt.status(context),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (GroqStt.ready(context)) Sage else TextMuted
                    )
                }
                SectionLabel("Language")
                ChoiceChips(
                    options = listOf(
                        "en-IN" to "English",
                        "ta-IN" to "Tamil",
                        "auto" to "English + Tamil"
                    ),
                    selected = settings.speechLanguage,
                    onSelect = { code ->
                        AppSettings.update { it.copy(speechLanguage = code) }
                    }
                )
                if (settings.speechLanguage != "en-IN" && Brain.providerOrder().isEmpty()) {
                    Text(
                        "Tamil needs a Groq API key in AI & Voice Slots.",
                        style = MaterialTheme.typography.bodySmall,
                        color = CrimsonSoft
                    )
                }
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Voice output (TTS)",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                ChoiceChips(
                    options = listOf(
                        "sherpa" to "Offline (Sherpa Piper VITS)",
                        "cloud_api" to "Cloud TTS API"
                    ),
                    selected = com.july.assistant.TtsMode.parse(settings.ttsProvider).id,
                    onSelect = { provider ->
                        AppSettings.update { it.copy(ttsProvider = provider) }
                    }
                )
                Text(
                    VoiceOutput.status(context),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (VoiceOutput.canSpeak(context, false)) Sage else TextMuted
                )
                if (com.july.assistant.TtsMode.parse(settings.ttsProvider) == com.july.assistant.TtsMode.OFFLINE_SHERPA) {
                    InfoRow(
                        "Model pack",
                        if (sherpaInstalled) {
                            "Downloaded (${com.july.assistant.ModelDownloadManager.sherpaTtsSizeMb(context)} MB)"
                        } else {
                            "~${com.july.assistant.ModelDownloadManager.sherpaPackSizeMb()} MB on-demand (Piper VITS, English)"
                        }
                    )
                    Text(
                        if (sherpaInstalled) {
                            "Offline · Piper VITS ready in app-private storage (no voice cloning)."
                        } else {
                            "Downloads model.onnx, tokens.txt and espeak-ng-data into files/tts_models/en_IN/."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sherpaInstalled) Sage else TextMuted
                    )
                    if (dlState.activeId == "sherpa-tts-en") {
                        Text(
                            "${dlState.message} (${(dlState.progress * 100).toInt()}%)",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = Sage
                        )
                    } else if (!dlState.error.isNullOrBlank()) {
                        Text(dlState.error!!, style = MaterialTheme.typography.labelSmall, color = CrimsonSoft)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!sherpaInstalled) {
                            GlassButton(
                                text = if (dlState.activeId == "sherpa-tts-en") "Cancel" else "Download ${com.july.assistant.ModelDownloadManager.sherpaPackSizeMb()} MB",
                                onClick = {
                                    if (dlState.activeId == "sherpa-tts-en") {
                                        com.july.assistant.ModelDownloadManager.cancel()
                                    } else {
                                        scope.launch {
                                            val res = com.july.assistant.ModelDownloadManager.downloadPack(
                                                context = context,
                                                packId = "sherpa-tts-en",
                                                targetDir = com.july.assistant.ModelDownloadManager.sherpaEnglishDir(context),
                                                specs = com.july.assistant.ModelDownloadManager.sherpaTtsSpecs
                                            )
                                            sherpaInstalled = res.isSuccess ||
                                                com.july.assistant.ModelDownloadManager.isSherpaTtsDownloaded(context)
                                        }
                                    }
                                }
                            )
                        } else {
                            GlassButton(
                                text = "Delete pack",
                                primary = false,
                                danger = true,
                                onClick = {
                                    com.july.assistant.ModelDownloadManager.deleteSherpaTts(context)
                                    sherpaInstalled = false
                                }
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton(
                        text = "Test English",
                        onClick = { testLocalVoice(context, "en") },
                        primary = false
                    )
                    GlassButton(
                        text = "Test Tamil",
                        onClick = { testLocalVoice(context, "ta") },
                        primary = false
                    )
                }
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Real-Time Live Voice",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                SettingSwitch(
                    title = "Real-Time Live Voice (Gemini)",
                    subtitle = "Sub-second Gemini Live conversation with instant barge-in. " +
                        "Needs a Gemini-format Brain key; falls back automatically when offline.",
                    checked = settings.liveVoice,
                    onChange = { on -> AppSettings.update { it.copy(liveVoice = on) } }
                )
                Text(
                    "The Live model and extended thinking toggle are in AI & Voice Slots.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
            }
        }
    }
}

@Composable
fun BehaviourPage(
    modifier: Modifier,
    running: Boolean,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val settings by AppSettings.state.collectAsState()
    var wakeInput by remember { mutableStateOf(settings.customWakePhrase) }

    SettingsSubPage(
        modifier = modifier,
        title = "Behaviour",
        subtitle = "Wake word, reply style, confirmations and the listening service.",
        onBack = onBack
    ) {
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Wake & replies",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                SettingSwitch(
                    title = "Require \"Hey July\"",
                    subtitle = "Off: every sentence is treated as a command.",
                    checked = settings.wakeWordRequired,
                    onChange = { on -> AppSettings.update { it.copy(wakeWordRequired = on) } }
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
                        label = { Text("Wake phrase") }
                    )
                    GlassButton(
                        text = "Save",
                        onClick = {
                            AppSettings.update {
                                it.copy(customWakePhrase = wakeInput.trim().ifEmpty { "hey july" })
                            }
                            wakeInput = wakeInput.trim().ifEmpty { "hey july" }
                        }
                    )
                }
                SettingSwitch(
                    title = "Speak replies",
                    subtitle = "Off for silent actions and confirmations.",
                    checked = settings.speakReplies,
                    onChange = { on -> AppSettings.update { it.copy(speakReplies = on) } }
                )
                SettingSwitch(
                    title = "Brief answers",
                    subtitle = "Keeps spoken replies to a sentence or two.",
                    checked = settings.briefReplies,
                    onChange = { on -> AppSettings.update { it.copy(briefReplies = on) } }
                )
                SettingSwitch(
                    title = "Listen only while the screen is on",
                    subtitle = "Saves battery in your pocket.",
                    checked = settings.listenOnlyScreenOn,
                    onChange = { on -> AppSettings.update { it.copy(listenOnlyScreenOn = on) } }
                )
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Actions & safety",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                SettingSwitch(
                    title = "Allow phone calls",
                    subtitle = "July announces and asks before dialling.",
                    checked = settings.allowCalls,
                    onChange = { on -> AppSettings.update { it.copy(allowCalls = on) } }
                )
                SettingSwitch(
                    title = "Confirm before sending messages",
                    subtitle = "Off sends to saved contacts immediately; unknown numbers still ask.",
                    checked = settings.confirmBeforeSending,
                    onChange = { on ->
                        AppSettings.update { it.copy(confirmBeforeSending = on) }
                    }
                )
                SettingSwitch(
                    title = "Dry run",
                    subtitle = "July says what it would do but never touches the phone.",
                    checked = settings.dryRun,
                    onChange = { on -> AppSettings.update { it.copy(dryRun = on) } }
                )
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Service",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                Text(
                    if (running) "July is running in the foreground."
                    else "July is stopped.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassButton(
                        text = "Start listening",
                        onClick = onStart,
                        enabled = !running,
                        modifier = Modifier.weight(1f)
                    )
                    GlassButton(
                        text = "Stop",
                        onClick = onStop,
                        enabled = running,
                        primary = false,
                        danger = running,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
fun AppsDefaultsPage(modifier: Modifier, onBack: () -> Unit) {
    SettingsSubPage(
        modifier = modifier,
        title = "Apps & Defaults",
        subtitle = "Default apps and routing rules for everyday commands.",
        onBack = onBack
    ) {
        item { MediaDefaultsCard() }
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Routing defaults",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                InfoRow("Music", "Default music app above; explicit apps always win")
                InfoRow("Maps", "Google Maps navigation with destination confirmation")
                InfoRow("Browser", "Chrome tabs are read and switched by title")
                InfoRow("Play Store", "Search only; installs, updates and purchases stay manual")
                InfoRow("Food apps", "Search only; cart, checkout and payment are refused")
                InfoRow("YouTube", "Video results require the Videos tab before selection")
            }
        }
    }
}

@Composable
fun PermissionsPage(
    modifier: Modifier,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onBack: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onAllowSms: () -> Unit
) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh += 1
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh += 1 }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh += 1 }

    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED

    // Reading `refresh` keeps every status live after returning from Settings.
    val micOn = refresh >= 0 && granted(Manifest.permission.RECORD_AUDIO)
    val locationOn = refresh >= 0 && (
        granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        )
    val smsOn = refresh >= 0 && granted(Manifest.permission.SEND_SMS)
    val notificationsOn = refresh >= 0 && (
        context.getSystemService(android.app.NotificationManager::class.java)
            ?.areNotificationsEnabled() ?: false
        )
    val writeSettingsOn = refresh >= 0 && AndroidSettings.System.canWrite(context)
    val dndOn = refresh >= 0 && (
        context.getSystemService(android.app.NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted ?: false
        )

    SettingsSubPage(
        modifier = modifier,
        title = "Permissions & Service",
        subtitle = "Tap any row to open the right Android settings screen.",
        onBack = onBack
    ) {
        item {
            GlassCard(contentPadding = PaddingValues(8.dp)) {
                GlassRow(
                    icon = JulyIcon.Shield,
                    title = "Accessibility Service",
                    subtitle = "Tap, scroll and read labels for voice automation",
                    trailingText = if (accessibilityEnabled) "On" else "Off",
                    trailingTone = if (accessibilityEnabled) GlassTone.Ready else GlassTone.Neutral,
                    onClick = onOpenAccessibility
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Settings,
                    title = "Modify System Settings",
                    subtitle = "Brightness and screen timeout writes",
                    trailingText = if (writeSettingsOn) "On" else "Off",
                    trailingTone = if (writeSettingsOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = {
                        launchSettings(
                            context,
                            Intent(
                                AndroidSettings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Voice,
                    title = "Do Not Disturb Access",
                    subtitle = "Silent and mute mode switching",
                    trailingText = if (dndOn) "On" else "Off",
                    trailingTone = if (dndOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = {
                        launchSettings(
                            context,
                            Intent(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                        )
                    }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Mic,
                    title = "Microphone",
                    subtitle = "Voice commands and conversation",
                    trailingText = if (micOn) "On" else "Off",
                    trailingTone = if (micOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = {
                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Vision,
                    title = "Location",
                    subtitle = "Maps, navigation and nearby searches",
                    trailingText = if (locationOn) "On" else "Off",
                    trailingTone = if (locationOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = {
                        locationLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Info,
                    title = "Notifications",
                    subtitle = "Foreground microphone notice and status alerts",
                    trailingText = if (notificationsOn) "On" else "Off",
                    trailingTone = if (notificationsOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = {
                        launchSettings(
                            context,
                            Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Messages,
                    title = "Notification access",
                    subtitle = "Read safe notifications aloud on request",
                    trailingText = if (notificationAccess) "On" else "Off",
                    trailingTone = if (notificationAccess) GlassTone.Ready else GlassTone.Neutral,
                    onClick = onOpenNotificationAccess
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Messages,
                    title = "SMS tools",
                    subtitle = "Send and read texts only when you ask",
                    trailingText = if (smsOn) "On" else "Off",
                    trailingTone = if (smsOn) GlassTone.Ready else GlassTone.Neutral,
                    onClick = onAllowSms
                )
            }
        }
        item {
            Text(
                "July asks for a permission only when a feature needs it. " +
                    "Password, PIN, OTP and banking screens stay blocked regardless of permissions.",
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted
            )
        }
    }
}

@Composable
fun AboutPrivacyPage(modifier: Modifier, onBack: () -> Unit) {
    val context = LocalContext.current
    SettingsSubPage(
        modifier = modifier,
        title = "About & Privacy",
        subtitle = "Version, on-device encryption and policy documents.",
        onBack = onBack
    ) {
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "About July",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                InfoRow("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                InfoRow("Cloud providers", Brain.providerOrder().size.toString())
                InfoRow("Cost", "Free tiers only")
                Text(
                    "July never enters passwords, PINs, OTPs or card details, and never " +
                        "opens payment or banking apps. Say \"stop\" or use the notification " +
                        "to stop it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
            }
        }
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LineIcon(JulyIcon.Lock, tint = Sage, modifier = Modifier.size(18.dp))
                    Text(
                        "Privacy & encryption",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                }
                BulletLine("API keys: DataStore 1.3.0 + Tink 1.24.0 + Android Keystore.")
                BulletLine("Zero telemetry: no analytics, crash reporting or tracking SDKs.")
                BulletLine("Release builds write no diagnostic, crash or replay log files.")
                BulletLine("FLAG_SECURE protects this screen; network traffic is HTTPS-only.")
                BulletLine("Profiles, contacts and aliases stay on this phone.")
                BulletLine("Command text reaches a cloud provider only when the cloud brain is on.")
                BulletLine("Profile values and replies with personal data are never sent to cloud voice.")
                BulletLine("Cloned voice clips stay strictly on this phone (files/voices/) and are excluded from backups.")
                SoftDivider()
                Text(
                    "\"Multilingual Pocket TTS\" by Thanushttk (https://huggingface.co/Thanushttk/pocket-tts-multilingual) — CC BY 4.0, converted to GGUF by codebucketsolutions/pocket-tts-multilingual-GGUF; built on Pocket TTS by Kyutai.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
            }
        }
        item {
            GlassCard(contentPadding = PaddingValues(8.dp)) {
                GlassRow(
                    icon = JulyIcon.Shield,
                    title = "SECURITY.md",
                    subtitle = "How secrets are stored and how to report a vulnerability",
                    onClick = { openUrl(context, "https://github.com/Abdul-malik109/JulyAssistant/blob/main/SECURITY.md") }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Lock,
                    title = "PRIVACY.md",
                    subtitle = "What data is accessed and what leaves the device",
                    onClick = { openUrl(context, "https://github.com/Abdul-malik109/JulyAssistant/blob/main/PRIVACY.md") }
                )
                SoftDivider()
                GlassRow(
                    icon = JulyIcon.Check,
                    title = "LICENSE",
                    subtitle = "MIT License",
                    onClick = { openUrl(context, "https://github.com/Abdul-malik109/JulyAssistant/blob/main/LICENSE") }
                )
            }
        }
    }
}

@Composable
private fun BulletLine(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top
    ) {
        LineIcon(
            JulyIcon.Check,
            tint = Sage,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(14.dp)
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
    }
}

private fun launchSettings(context: Context, intent: Intent) {
    val safe = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(safe) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(
                    AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun testVoice(context: Context, lang: String) {
    runCatching {
        context.startService(
            Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_TEST_VOICE)
                .putExtra(AssistantService.EXTRA_VOICE_LANG, lang)
        )
    }
}

private fun testLocalVoice(context: Context, lang: String) {
    runCatching {
        context.startService(
            Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_TEST_LOCAL_VOICE)
                .putExtra(AssistantService.EXTRA_VOICE_LANG, lang)
        )
    }
}
