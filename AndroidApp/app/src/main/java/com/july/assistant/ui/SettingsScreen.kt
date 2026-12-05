package com.july.assistant.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.july.assistant.ApiKeys
import com.july.assistant.AppSettings
import com.july.assistant.AssistantService
import com.july.assistant.Brain
import com.july.assistant.BrainState
import com.july.assistant.BuildConfig
import com.july.assistant.CrashLog
import com.july.assistant.GroqStt
import com.july.assistant.VoiceOutput
import com.july.assistant.ProtectedApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    running: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onAllowSms: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onShare: (String) -> Unit
) {
    val settings by AppSettings.state.collectAsState()
    val brainError by BrainState.lastError.collectAsState()
    val context = LocalContext.current
    var wakeInput by remember { mutableStateOf(settings.customWakePhrase) }
    var crashText by remember { mutableStateOf(CrashLog.read(context)) }
    val smsReady = ContextCompat.checkSelfPermission(
        context, Manifest.permission.SEND_SMS
    ) == PackageManager.PERMISSION_GRANTED

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "Settings",
                title = "Make July yours",
                subtitle = "Keys and details stay on this phone. Free providers only."
            )
        }

        // ---------------------------------------------------------------- brain
        item {
            SectionCard(
                title = "Cloud brain",
                subtitle = "Only the recognised command text is sent. July tries these in order and " +
                    "falls back automatically when one is rate-limited."
            ) {
                SettingSwitch(
                    title = "Use the cloud brain",
                    subtitle = "Off means simple English commands only, fully on-device.",
                    checked = settings.cloudEnabled,
                    onChange = { on -> AppSettings.update { it.copy(cloudEnabled = on) } }
                )
                SectionLabel("Preferred provider")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProviderChip("auto", "Auto", settings.brainProvider)
                    ProviderChip("groq", "Groq", settings.brainProvider)
                    ProviderChip("gemini", "Gemini", settings.brainProvider)
                }
                if (brainError.isNotBlank()) {
                    Text(
                        brainError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        item {
            GroqCard()
        }
        item {
            GeminiCard()
        }

        // ---------------------------------------------------------------- voice
        item {
            SectionCard(
                title = "Voice",
                subtitle = "A natural female Indian English and Tamil voice, generated on the " +
                    "phone. If the offline model is missing, July falls back to the best " +
                    "female voice installed on the phone."
            ) {
                SettingSwitch(
                    title = "On-device neural voice",
                    subtitle = "Sherpa-ONNX VITS, English (India) and Tamil. No network, no quota.",
                    checked = settings.offlineVoice,
                    onChange = { on -> AppSettings.update { it.copy(offlineVoice = on) } }
                )
                Text(
                    VoiceOutput.status(context),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (VoiceOutput.engineAvailable())
                        MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { testLocalVoice(context, "en") }) {
                        Text("Test English")
                    }
                    OutlinedButton(onClick = { testLocalVoice(context, "ta") }) {
                        Text("Test Tamil")
                    }
                }
                SettingSwitch(
                    title = "Natural phone voice",
                    subtitle = "Prefer the best female voice installed on the phone for the fallback.",
                    checked = settings.naturalVoice,
                    onChange = { on -> AppSettings.update { it.copy(naturalVoice = on) } }
                )
                SectionLabel("Phone fallback voice")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { testVoice(context, "en") }) { Text("Next English voice") }
                    OutlinedButton(onClick = { testVoice(context, "ta") }) { Text("Next Tamil voice") }
                }
                Text(
                    "Each tap hears and saves the next installed phone voice. Install " +
                        "English (India) and Tamil data in Speech Services by Google.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "To enable the offline voice, copy the Sherpa-ONNX AAR to app/libs and a " +
                        "VITS model to files/tts_models/en_IN and ta_IN (model.onnx + tokens.txt).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ---------------------------------------------------------------- speech
        item {
            SectionCard(title = "Speech recognition") {
                SettingSwitch(
                    title = "Groq Whisper",
                    subtitle = "whisper-large-v3-turbo: the best Indian-accent and Tanglish accuracy. " +
                        "Uses the Groq key and works only online.",
                    checked = settings.groqWhisperStt,
                    onChange = { on -> AppSettings.update { it.copy(groqWhisperStt = on) } }
                )
                Text(
                    GroqStt.status(context),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (GroqStt.ready(context)) MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingSwitch(
                    title = "Phone speech recognition",
                    subtitle = "Fallback when Whisper is off or offline. Then July's bundled model.",
                    checked = settings.useSystemSpeech,
                    onChange = { on -> AppSettings.update { it.copy(useSystemSpeech = on) } }
                )
                SectionLabel("Language")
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
                if (settings.speechLanguage != "en-IN" && Brain.providerOrder().isEmpty()) {
                    Text(
                        "Tamil needs a cloud key for understanding. Add one above.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // ---------------------------------------------------------------- behaviour
        item {
            SectionCard(title = "Behaviour") {
                SettingSwitch(
                    title = "Require \"Hey July\"",
                    subtitle = "Off: every sentence is treated as a command.",
                    checked = settings.wakeWordRequired,
                    onChange = { on -> AppSettings.update { it.copy(wakeWordRequired = on) } }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = wakeInput,
                        onValueChange = { wakeInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Wake phrase") }
                    )
                    Button(onClick = {
                        AppSettings.update {
                            it.copy(customWakePhrase = wakeInput.trim().ifEmpty { "hey july" })
                        }
                    }) { Text("Save") }
                }
                SettingSwitch(
                    title = "Allow phone calls",
                    subtitle = "July announces and asks before dialling.",
                    checked = settings.allowCalls,
                    onChange = { on -> AppSettings.update { it.copy(allowCalls = on) } }
                )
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
                    title = "Dry run",
                    subtitle = "July says what it would do but never touches the phone.",
                    checked = settings.dryRun,
                    onChange = { on -> AppSettings.update { it.copy(dryRun = on) } }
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
            SectionCard(title = "Service") {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onStart, enabled = !running, modifier = Modifier.weight(1f)) {
                        Text("Start listening")
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = running,
                        modifier = Modifier.weight(1f)
                    ) { Text("Stop") }
                }
            }
        }

        // ---------------------------------------------------------------- permissions
        item {
            SectionCard(
                title = "Permissions",
                subtitle = "July needs these to act on the phone."
            ) {
                PermissionRow(
                    title = "Accessibility",
                    detail = if (accessibilityEnabled) "On — July can tap and type."
                    else "Off — July cannot act.",
                    on = accessibilityEnabled,
                    onClick = onOpenAccessibility
                )
                PermissionRow(
                    title = "Notification access",
                    detail = if (notificationAccess) "On — July can read safe notifications."
                    else "Off — optional.",
                    on = notificationAccess,
                    onClick = onOpenNotificationAccess
                )
                PermissionRow(
                    title = "SMS tools",
                    detail = if (smsReady) "On — July can send and read texts."
                    else "Off — optional.",
                    on = smsReady,
                    onClick = onAllowSms
                )
                Text(
                    "Protected apps: ${ProtectedApps.count()} rules, plus built-in payment and " +
                        "banking blocks. PIN, OTP and card screens are always refused.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ---------------------------------------------------------------- privacy
        item {
            SectionCard(
                title = "Privacy",
                subtitle = "Profiles, contacts, aliases, keys and history never leave the phone."
            ) {
                listOf(
                    "Command text → cloud provider only when the cloud brain is on.",
                    "Profile values → never sent to any model.",
                    "Microphone audio → Groq Whisper when the key and network are available; otherwise the phone.",
                    "Voice output → generated on the device; the phone voice is the local fallback.",
                    "Replies with saved phone/email/address → never sent to a cloud voice."
                ).forEach { line ->
                    Text("•  $line", style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onShare(com.july.assistant.AuditLog.exportText()) }) {
                        Text("Export history")
                    }
                    TextButton(onClick = { com.july.assistant.AuditLog.clear() }) {
                        Text("Clear history")
                    }
                }
            }
        }

        if (crashText.isNotBlank()) {
            item {
                SectionCard(title = "Last crash") {
                    Text(
                        crashText.lineSequence().take(10).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onShare(crashText) }) { Text("Share") }
                        TextButton(onClick = {
                            CrashLog.clear(context)
                            crashText = ""
                        }) { Text("Clear") }
                    }
                }
            }
        }

        item {
            SectionCard(title = "About") {
                InfoRow("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                InfoRow("Cloud providers", Brain.providerOrder().size.toString())
                InfoRow("Cost", "Free tiers only")
                Text(
                    "July never enters passwords, PINs, OTPs or card details, and never opens " +
                        "payment or banking apps. Say \"stop\" or use the notification to stop it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ProviderChip(id: String, label: String, selected: String) {
    if (selected == id) {
        Button(onClick = { AppSettings.update { it.copy(brainProvider = id) } }) {
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    } else {
        OutlinedButton(onClick = { AppSettings.update { it.copy(brainProvider = id) } }) {
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun GroqCard() {
    val spec = ApiKeys.spec("groq")
    val settings by AppSettings.state.collectAsState()
    var keyInput by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(settings.groqModels) }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(ApiKeys.has("groq")) }
    val scope = rememberCoroutineScope()

    SectionCard(
        title = "Groq (primary brain and Whisper)",
        subtitle = "One free key powers both the brain and speech recognition. Key status: " +
            ApiKeys.source("groq")
    ) {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text(spec?.label ?: "Groq API key") },
            placeholder = { Text(spec?.hint ?: "gsk_…", style = MaterialTheme.typography.bodySmall) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                message = when {
                    keyInput.isBlank() -> "Paste a key first."
                    ApiKeys.save("groq", keyInput) -> {
                        keyInput = ""
                        saved = true
                        "Key saved encrypted on this phone."
                    }
                    else -> "Could not save the key."
                }
            }) { Text("Save key") }
            OutlinedButton(onClick = {
                ApiKeys.clear("groq")
                saved = false
                message = "Key forgotten."
            }) { Text("Forget") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { Brain.probe("groq") }
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
        }

        SectionLabel("Model chain")
        OutlinedTextField(
            value = models,
            onValueChange = {
                models = it
                message = ""
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            label = { Text("One model id per line, tried in order") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Button(onClick = {
            val ids = models.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            AppSettings.update { it.copy(groqModels = models) }
            message = if (ids.isEmpty()) {
                "Add at least one Groq model id."
            } else {
                "Saved ${ids.size} Groq models."
            }
        }) { Text("Save models") }
        Text(
            "Defaults: qwen/qwen3.8-27b, then openai/gpt-oss-120b. Groq's free tier is separate " +
                "from Gemini's, so July almost never runs out.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.contains("Connected") || message.contains("saved") ||
                    message.contains("Saved")
                ) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (saved) {
            Text(
                "Groq is tried first; Gemini and then the on-device brain are the fallbacks.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun GeminiCard() {
    val spec = ApiKeys.spec("gemini")
    val settings by AppSettings.state.collectAsState()
    var keyInput by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(settings.geminiModels) }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(ApiKeys.has("gemini")) }
    val scope = rememberCoroutineScope()

    SectionCard(
        title = "Google Gemini (fallback)",
        subtitle = "A free Google AI Studio key. Groq keys do not work here. " +
            "July uses Gemini only after Groq fails."
    ) {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text(spec?.label ?: "Google AI Studio key") },
            placeholder = { Text(spec?.hint ?: "AIza…", style = MaterialTheme.typography.bodySmall) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                message = when {
                    keyInput.isBlank() -> "Paste a key first."
                    ApiKeys.save("gemini", keyInput) -> {
                        keyInput = ""
                        saved = true
                        "Key saved encrypted on this phone."
                    }
                    else -> "Could not save the key."
                }
            }) { Text("Save key") }
            OutlinedButton(onClick = {
                ApiKeys.clear("gemini")
                saved = false
                message = "Key forgotten."
            }) { Text("Forget") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { Brain.probe("gemini") }
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
        }

        SectionLabel("Gemini model chain")
        OutlinedTextField(
            value = models,
            onValueChange = {
                models = it
                message = ""
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            label = { Text("One model id per line, tried in order") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Button(onClick = {
            val ids = models.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            AppSettings.update { it.copy(geminiModels = models) }
            message = if (ids.isEmpty()) {
                "Add at least one Gemini model id."
            } else {
                "Saved ${ids.size} Gemini models."
            }
        }) { Text("Save models") }
        Text(
            "Defaults: gemini-2.5-flash, gemini-2.5-flash-lite, gemini-2.0-flash. " +
                "Keep billing disabled in Google AI Studio — that is what keeps this free.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.contains("Connected") || message.contains("saved") ||
                    message.contains("Saved")
                ) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (saved) {
            Text(
                "Free AI Studio quota is separate from Groq's free tier.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    on: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (on) {
            StatusPill("On", true)
        } else {
            OutlinedButton(onClick = onClick, shape = RoundedCornerShape(14.dp)) {
                Text("Enable", style = MaterialTheme.typography.labelSmall)
            }
        }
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
