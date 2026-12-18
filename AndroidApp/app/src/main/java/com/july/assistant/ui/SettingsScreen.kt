package com.july.assistant.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.july.assistant.ApiKeys
import com.july.assistant.ApiFormat
import com.july.assistant.AppSettings
import com.july.assistant.AssistantService
import com.july.assistant.Brain
import com.july.assistant.BrainState
import com.july.assistant.BuildConfig
import com.july.assistant.Byok
import com.july.assistant.CrashLog
import com.july.assistant.DiagnosticLogger
import com.july.assistant.JulyAccessibilityService
import com.july.assistant.GroqStt
import com.july.assistant.JevClient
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "Settings",
                title = "Make July yours",
                subtitle = "Keys and details stay on this phone. Free providers only."
            )
        }

        // ---------------------------------------------------------------- BYOK slots
        item { BrainSlotCard() }
        item { SttSlotCard() }
        item { TtsSlotCard() }
        item { SlotHealthCard() }
        item { JevSlotCard() }
        item { MediaDefaultsCard() }

        // ---------------------------------------------------------------- voice
        item {
            SectionCard(
                title = "Voice",
                subtitle = "A natural female Indian English and Tamil voice, generated on the " +
                    "phone. If the offline model is missing, July falls back to the best " +
                    "female voice installed on the phone."
            ) {
                SettingSwitch(
                    title = "Real-Time Live Voice (Gemini)",
                    subtitle = "Sub-second Gemini Live conversation with instant barge-in. " +
                        "Needs a Gemini-format Brain key; falls back automatically when offline.",
                    checked = settings.liveVoice,
                    onChange = { on -> AppSettings.update { it.copy(liveVoice = on) } }
                )
                Text(
                    VoiceOutput.status(context),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (VoiceOutput.canSpeak(context, false))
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
                    title = "Hosted Whisper (STT slot)",
                    subtitle = "OpenAI-compatible Whisper. Best Indian-accent and Tanglish accuracy; " +
                        "uses the STT slot above and works only online.",
                    checked = settings.sttProvider == "whisper",
                    onChange = { on ->
                        AppSettings.update { it.copy(sttProvider = if (on) "whisper" else "system") }
                        GroqStt.reset()
                    }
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
                    title = "Confirm before sending messages",
                    subtitle = "Off sends to saved contacts immediately; unknown numbers still ask.",
                    checked = settings.confirmBeforeSending,
                    onChange = { on ->
                        AppSettings.update { it.copy(confirmBeforeSending = on) }
                    }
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
                OutlinedButton(onClick = {
                    val svc = JulyAccessibilityService.instance
                    val nodes = svc?.diagnosticTree().orEmpty()
                    DiagnosticLogger.writeManualSnapshot(
                        context,
                        nodes,
                        svc?.currentPackage(),
                        note = "Settings → Export Debug Report"
                    )
                    onShare(
                        DiagnosticLogger.readManualSnapshot(context)
                            .ifBlank { "No debug snapshot could be captured." }
                    )
                }) {
                    Text("Copy / Export Debug Report")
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
private fun ChoiceChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (id, label) ->
            if (id == selected) {
                Button(onClick = { onSelect(id) }) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            } else {
                OutlinedButton(onClick = { onSelect(id) }) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun BrainSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var format by remember { mutableStateOf(settings.brainFormat) }
    var base by remember { mutableStateOf(settings.brainBaseUrl) }
    var model by remember { mutableStateOf(settings.brainModel) }
    var fallbacks by remember { mutableStateOf(settings.brainFallbackModels) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    SectionCard(
        title = "Slot 1 · Brain (LLM)",
        subtitle = "Any provider, three wire formats. Paste a key and July detects the format " +
            "and base URL. Pasted full endpoints are normalised automatically. Key status: " +
            ApiKeys.source("brain")
    ) {
        ChoiceChips(
            options = listOf(
                "auto" to "Auto-detect",
                "openai" to "OpenAI-Compatible",
                "anthropic" to "Anthropic",
                "gemini" to "Google Gemini"
            ),
            selected = format,
            onSelect = { format = it }
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { value ->
                keyInput = value
                if (value.isNotBlank()) {
                    val detected = ApiFormat.detect(value)
                    if (format == "auto") format = detected.id
                    if (base.isBlank()) base = ApiFormat.defaultBase(value)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("API key") },
            placeholder = { Text("gsk_… / sk-ant-… / AIza… / sk-…", style = MaterialTheme.typography.bodySmall) }
        )
        OutlinedTextField(
            value = base,
            onValueChange = { base = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Base URL (blank = auto)") },
            placeholder = { Text("https://api.groq.com/openai/v1") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Model ID (any model)") },
            placeholder = { Text("openai/gpt-oss-120b") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        OutlinedTextField(
            value = fallbacks,
            onValueChange = { fallbacks = it },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            label = { Text("Fallback model IDs (one per line)") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                var savedKey = true
                if (keyInput.isNotBlank()) savedKey = ApiKeys.save("brain", keyInput)
                AppSettings.update {
                    it.copy(
                        brainFormat = format,
                        brainBaseUrl = base.trim(),
                        brainModel = model.trim().ifBlank { "openai/gpt-oss-120b" },
                        brainFallbackModels = fallbacks.trim()
                    )
                }
                Brain.forgetDiscovery()
                keyInput = ""
                message = if (savedKey) "Brain slot saved." else "Could not save the key."
            }) { Text("Save slot") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { Brain.probe("brain") }
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
            OutlinedButton(onClick = {
                ApiKeys.clear("brain")
                Brain.forgetDiscovery()
                message = "Brain key forgotten."
            }) { Text("Forget") }
        }
        Text(
            "Active: ${Brain.activeLine()}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.startsWith("Connected") || message.contains("saved"))
                    MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SttSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(settings.sttProvider) }
    var useBrain by remember { mutableStateOf(settings.sttUseBrainKey) }
    var base by remember { mutableStateOf(settings.sttBaseUrl) }
    var model by remember { mutableStateOf(settings.sttModel) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    SectionCard(
        title = "Slot 2 · Speech-to-text",
        subtitle = "Whisper through any OpenAI-compatible endpoint, or the phone's own " +
            "recogniser. If neither is available, July asks you to check your connection " +
            "or configure speech in Settings."
    ) {
        ChoiceChips(
            options = listOf(
                "whisper" to "OpenAI-Compatible Whisper",
                "system" to "On-Device Android Speech"
            ),
            selected = provider,
            onSelect = { provider = it }
        )
        SettingSwitch(
            title = "Use the Brain key",
            subtitle = "Reuses Slot 1 when it points at a Whisper-capable OpenAI-compatible host.",
            checked = useBrain,
            onChange = { useBrain = it }
        )
        OutlinedTextField(
            value = base,
            onValueChange = { base = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Base URL (blank = Brain/Groq)") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("API key (optional)") }
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Model ID") },
            placeholder = { Text("whisper-large-v3-turbo / whisper-1") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (keyInput.isNotBlank()) ApiKeys.save("stt", keyInput)
                AppSettings.update {
                    it.copy(
                        sttProvider = provider,
                        sttUseBrainKey = useBrain,
                        sttBaseUrl = base.trim(),
                        sttModel = model.trim().ifBlank { "whisper-large-v3-turbo" }
                    )
                }
                keyInput = ""
                GroqStt.reset()
                message = "STT slot saved."
            }) { Text("Save slot") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        message = if (provider == "system") "Using the Android recogniser."
                        else withContext(Dispatchers.IO) { GroqStt.probe() }
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
            OutlinedButton(onClick = {
                ApiKeys.clear("stt")
                message = "STT key forgotten."
            }) { Text("Forget") }
        }
        Text(
            GroqStt.status(androidx.compose.ui.platform.LocalContext.current),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.startsWith("Connected") || message.contains("saved"))
                    MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TtsSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(settings.ttsProvider) }
    var base by remember { mutableStateOf(settings.ttsBaseUrl) }
    var model by remember { mutableStateOf(settings.ttsModel) }
    var voice by remember { mutableStateOf(settings.ttsVoice) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    SectionCard(
        title = "Slot 3 · Voice output",
        subtitle = "Sherpa-ONNX stays fully offline. Hosted TTS uses any OpenAI-compatible " +
            "/audio/speech endpoint. Android's built-in voice is the final fallback."
    ) {
        ChoiceChips(
            options = listOf(
                "sherpa" to "Sherpa-ONNX",
                "openai" to "OpenAI-Compatible TTS",
                "system" to "Android Voice"
            ),
            selected = provider,
            onSelect = { provider = it }
        )
        OutlinedTextField(
            value = base,
            onValueChange = { base = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Base URL (hosted only)") },
            placeholder = { Text("https://api.openai.com/v1") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("API key (hosted only)") }
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Model ID / voice family") },
            placeholder = { Text("tts-1 / en_IN") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        OutlinedTextField(
            value = voice,
            onValueChange = { voice = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Voice ID") },
            placeholder = { Text("nova / ta_IN") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (keyInput.isNotBlank()) ApiKeys.save("tts", keyInput)
                AppSettings.update {
                    it.copy(
                        ttsProvider = provider,
                        ttsBaseUrl = base.trim(),
                        ttsModel = model.trim().ifBlank { "tts-1" },
                        ttsVoice = voice.trim().ifBlank { "nova" }
                    )
                }
                keyInput = ""
                message = "TTS slot saved."
            }) { Text("Save slot") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        message = if (provider == "openai") {
                            withContext(Dispatchers.IO) { VoiceOutput.probe() }
                        } else {
                            "Using the ${if (provider == "sherpa") "Sherpa" else "Android"} voice."
                        }
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
            OutlinedButton(onClick = {
                ApiKeys.clear("tts")
                message = "TTS key forgotten."
            }) { Text("Forget") }
        }
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.startsWith("Connected") || message.contains("saved"))
                    MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SlotHealthCard() {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var brain by remember { mutableStateOf("Not checked yet.") }
    var stt by remember { mutableStateOf("Not checked yet.") }
    var tts by remember { mutableStateOf("Not checked yet.") }

    SectionCard(
        title = "Test All 3 Slots",
        subtitle = "Each probe is independent and shows the exact HTTP status and latency."
    ) {
        Button(
            enabled = !busy,
            onClick = {
                busy = true
                scope.launch {
                    val results = withContext(Dispatchers.IO) {
                        Triple(Brain.probe("brain"), GroqStt.probe(), VoiceOutput.probe())
                    }
                    brain = results.first
                    stt = results.second
                    tts = results.third
                    busy = false
                }
            }
        ) { Text(if (busy) "Testing all…" else "Test all 3") }
        HealthLine("Brain", brain)
        HealthLine("STT", stt)
        HealthLine("TTS", tts)
    }
}

@Composable
private fun HealthLine(label: String, result: String) {
    Text(
        "$label: $result",
        style = MaterialTheme.typography.bodySmall,
        color = if (result.startsWith("Connected")) MaterialTheme.colorScheme.secondary
        else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun JevSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    SectionCard(
        title = "Visual & Decision Co-Processor (TypeSafe Jev)",
        subtitle = "Optional jev-${JevClient.VERSION} System One engine. Powers 'which one is " +
            "best?', visual UI coordinate fallback, screen safety scoring and contact " +
            "disambiguation. Key status: ${ApiKeys.source("jev")}"
    ) {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("Jev API key") },
            placeholder = { Text("Paste your TypeSafe key", style = MaterialTheme.typography.bodySmall) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (keyInput.isBlank()) {
                    message = "Paste a key first."
                } else {
                    message = if (ApiKeys.save("jev", keyInput)) {
                        keyInput = ""
                        "Jev key saved encrypted on this phone."
                    } else {
                        "Could not save the key."
                    }
                }
            }) { Text("Save key") }
            OutlinedButton(
                enabled = !testing,
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { JevClient.probe() }
                        testing = false
                    }
                }
            ) { Text(if (testing) "Testing…" else "Test Jev Key") }
            OutlinedButton(onClick = {
                ApiKeys.clear("jev")
                message = "Jev key forgotten."
            }) { Text("Forget") }
        }
        SettingSwitch(
            title = "Use Jev for visual decisions",
            subtitle = "When off, July uses local layout heuristics only.",
            checked = settings.jevEnabled,
            onChange = { on -> AppSettings.update { it.copy(jevEnabled = on) } }
        )
        SettingSwitch(
            title = "Jev screen safety gate",
            subtitle = "Adds a fast TypeSafe Score check before sensitive screen actions. " +
                "ActionPolicy always remains the final authority.",
            checked = settings.jevSafetyGate,
            onChange = { on -> AppSettings.update { it.copy(jevSafetyGate = on) } }
        )
        Text(
            "Endpoint: ${JevClient.ENDPOINT}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.startsWith("Connected") || message.contains("saved"))
                    MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun MediaDefaultsCard() {
    val settings by AppSettings.state.collectAsState()
    var app by remember { mutableStateOf(settings.defaultMusicApp) }
    var saved by remember { mutableStateOf(false) }
    SectionCard(
        title = "Default music app",
        subtitle = "Used only when a play command does not name an app. Explicit apps " +
            "(“in YouTube”, “on Spotify”) always win."
    ) {
        OutlinedTextField(
            value = app,
            onValueChange = {
                app = it
                saved = false
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("App name") },
            placeholder = { Text("Echo Music") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                AppSettings.update { it.copy(defaultMusicApp = app.trim().ifBlank { "Echo Music" }) }
                saved = true
            }) { Text("Save") }
            if (saved) Text("Saved.", style = MaterialTheme.typography.labelSmall)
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
                        Brain.forgetDiscovery()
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
    var liveModel by remember { mutableStateOf(settings.geminiLiveModel) }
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
                        Brain.forgetDiscovery()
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
        SectionLabel("Gemini Live voice model")
        OutlinedTextField(
            value = liveModel,
            onValueChange = { liveModel = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Live model id") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val id = liveModel.trim()
                AppSettings.update {
                    it.copy(
                        geminiLiveModel = id.ifBlank { Brain.DEFAULT_GEMINI_LIVE }
                    )
                }
                message = "Saved the Live model."
            }) { Text("Save Live model") }
            OutlinedButton(onClick = {
                liveModel = Brain.DEFAULT_GEMINI_LIVE
                AppSettings.update { it.copy(geminiLiveModel = Brain.DEFAULT_GEMINI_LIVE) }
                message = "Live model reset to the default."
            }) { Text("Reset") }
        }
        SettingSwitch(
            title = "Extended thinking (Live)",
            subtitle = "Let the Live model reason before replying. Turn off if your Live " +
                "model rejects the thinking budget.",
            checked = settings.geminiExtendedThinking,
            onChange = { on -> AppSettings.update { it.copy(geminiExtendedThinking = on) } }
        )
        Text(
            "Defaults: gemini-3.8-flash, gemini-3.5-flash-lite. Live voice uses " +
                "gemini-3.1-flash-live-preview. Keep billing disabled in Google AI " +
                "Studio — that is what keeps this free.",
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
private fun ModelHealthCard() {
    val scope = rememberCoroutineScope()
    val settings by AppSettings.state.collectAsState()
    val activeProvider by BrainState.lastProvider.collectAsState()
    val activeModel by BrainState.lastModelId.collectAsState()
    val lastError by BrainState.lastError.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var groqResult by remember { mutableStateOf("Not checked yet.") }
    var geminiResult by remember { mutableStateOf("Not checked yet.") }
    var refreshNote by remember { mutableStateOf("") }

    SectionCard(
        title = "Model health",
        subtitle = "Sends one tiny 64-token ping to each provider and shows the exact " +
            "model, HTTP status and error. No command text is sent."
    ) {
        Text(
            "Active: " + when {
                activeProvider.isBlank() -> "Cloud Brain not configured"
                activeModel.isBlank() -> activeProvider
                else -> "$activeProvider · $activeModel"
            },
            style = MaterialTheme.typography.bodyMedium
        )
        if (lastError.isNotBlank()) {
            Text(
                "Last error: $lastError",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    busy = true
                    refreshNote = ""
                    scope.launch {
                        val pair = withContext(Dispatchers.IO) {
                            Brain.probe("groq") to Brain.probe("gemini")
                        }
                        groqResult = pair.first
                        geminiResult = pair.second
                        busy = false
                    }
                },
                enabled = !busy
            ) { Text(if (busy) "Checking…" else "Check both") }
            OutlinedButton(
                onClick = {
                    busy = true
                    refreshNote = ""
                    scope.launch {
                        val counts = withContext(Dispatchers.IO) {
                            val g = Brain.refreshModels("groq").size
                            val m = Brain.refreshModels("gemini").size
                            g to m
                        }
                        refreshNote = "Live lists: ${counts.first} Groq, ${counts.second} Gemini."
                        busy = false
                    }
                },
                enabled = !busy
            ) { Text("Refresh lists") }
        }
        Text(
            "Groq: $groqResult",
            style = MaterialTheme.typography.bodySmall,
            color = if (groqResult.startsWith("Connected")) MaterialTheme.colorScheme.secondary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            "Gemini: $geminiResult",
            style = MaterialTheme.typography.bodySmall,
            color = if (geminiResult.startsWith("Connected")) MaterialTheme.colorScheme.secondary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (refreshNote.isNotBlank()) {
            Text(
                refreshNote,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            "Saved chain: Groq ${Brain.groqModels().size} · Gemini ${Brain.geminiModels().size}. " +
                "A retired model is replaced automatically from the provider's live list.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (settings.geminiLiveModel.isNotBlank()) {
            Text(
                "Live model: ${settings.geminiLiveModel}",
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
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (on) {
            StatusPill("On", true)
        } else {
            OutlinedButton(
                onClick = onClick,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.padding(start = 12.dp)
            ) {
                Text("Enable", style = MaterialTheme.typography.labelSmall, maxLines = 1)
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
