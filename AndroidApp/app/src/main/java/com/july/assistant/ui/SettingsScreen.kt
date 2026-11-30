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
import com.july.assistant.SarvamVoice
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
                    ProviderChip("openrouter", "OpenRouter", settings.brainProvider)
                    ProviderChip("gemini", "Gemini", settings.brainProvider)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProviderChip("groq", "Groq", settings.brainProvider)
                    ProviderChip("cerebras", "Cerebras", settings.brainProvider)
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
            OpenRouterCard()
        }
        item {
            GeminiCard()
        }
        item {
            ProviderCard(
                id = "groq",
                title = "Groq",
                model = settings.groqModel,
                onModel = { value -> AppSettings.update { it.copy(groqModel = value) } }
            )
        }
        item {
            ProviderCard(
                id = "cerebras",
                title = "Cerebras",
                model = settings.cerebrasModel,
                onModel = { value -> AppSettings.update { it.copy(cerebrasModel = value) } }
            )
        }

        // ---------------------------------------------------------------- voice
        item {
            SectionCard(
                title = "Voice",
                subtitle = "Natural female Indian English and Tamil from Sarvam. If the " +
                    "credits run out, July switches to the phone's female voice automatically."
            ) {
                SettingSwitch(
                    title = "Natural female voice",
                    subtitle = "Prefer the best female voice installed on the phone for the fallback.",
                    checked = settings.naturalVoice,
                    onChange = { on -> AppSettings.update { it.copy(naturalVoice = on) } }
                )
                SettingSwitch(
                    title = "Sarvam neural voice",
                    subtitle = "bulbul:v3. The signup credit is one-time, so the phone voice is the safety net.",
                    checked = settings.sarvamTtsEnabled,
                    onChange = { on -> AppSettings.update { it.copy(sarvamTtsEnabled = on) } }
                )
                SarvamKeyRow()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = settings.sarvamVoiceEnglish,
                        onValueChange = { value ->
                            AppSettings.update { it.copy(sarvamVoiceEnglish = value.trim()) }
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("English speaker") },
                        placeholder = { Text("priya", style = MaterialTheme.typography.bodySmall) }
                    )
                    OutlinedTextField(
                        value = settings.sarvamVoiceTamil,
                        onValueChange = { value ->
                            AppSettings.update { it.copy(sarvamVoiceTamil = value.trim()) }
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Tamil speaker") },
                        placeholder = { Text("kavya", style = MaterialTheme.typography.bodySmall) }
                    )
                }
                Text(
                    "Voices: ${SarvamVoice.englishVoice()} · ${SarvamVoice.tamilVoice()}. " +
                        "Sarvam v3 names are lowercase and case-sensitive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    SarvamVoice.status(),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (SarvamVoice.ready()) MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { testSarvam(context, "en") }) { Text("Sarvam English") }
                    OutlinedButton(onClick = { testSarvam(context, "ta") }) { Text("Sarvam Tamil") }
                }
                Text(
                    "Replies that contain a saved phone number, email or address are always " +
                        "spoken by the phone, so they are never sent to Sarvam.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
            }
        }

        // ---------------------------------------------------------------- speech
        item {
            SectionCard(title = "Speech recognition") {
                SettingSwitch(
                    title = "Phone speech recognition",
                    subtitle = "Better with Indian accents and Tamil. Falls back to July's offline model.",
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
                    "Microphone audio → only the phone's speech recogniser.",
                    "Voice output → the sentence being spoken, to Sarvam if enabled.",
                    "Replies with saved phone/email/address → phone voice only."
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
private fun OpenRouterCard() {
    val spec = ApiKeys.spec("openrouter")
    val settings by AppSettings.state.collectAsState()
    var keyInput by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(settings.openRouterModels) }
    var message by remember { mutableStateOf("") }
    var quota by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(ApiKeys.has("openrouter")) }
    val scope = rememberCoroutineScope()

    SectionCard(
        title = "OpenRouter (recommended)",
        subtitle = "One free key, then a chain of free models. Key status: " +
            ApiKeys.source("openrouter")
    ) {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text(spec?.label ?: "OpenRouter API key") },
            placeholder = {
                Text(spec?.hint ?: "sk-or-v1-…", style = MaterialTheme.typography.bodySmall)
            }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                message = when {
                    keyInput.isBlank() -> "Paste a key first."
                    ApiKeys.save("openrouter", keyInput) -> {
                        keyInput = ""
                        saved = true
                        "Key saved encrypted on this phone."
                    }
                    else -> "Could not save the key."
                }
            }) { Text("Save key") }
            OutlinedButton(onClick = {
                ApiKeys.clear("openrouter")
                saved = false
                quota = ""
                message = "Key forgotten."
            }) { Text("Forget") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { Brain.probe("openrouter") }
                        message = result
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
        }

        SectionLabel("Free model chain")
        OutlinedTextField(
            value = models,
            onValueChange = {
                models = it
                message = ""
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
            label = { Text("One model id per line, tried in order") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val free = models.split('\n', ',', ';')
                    .map { it.trim() }
                    .filter { it.endsWith(":free") }
                    .distinct()
                AppSettings.update { it.copy(openRouterModels = models) }
                models = models
                message = if (free.isEmpty()) {
                    "No :free model ids found. Add at least one."
                } else {
                    "Saved ${free.size} free models. Paid ids are ignored automatically."
                }
            }) { Text("Save models") }
            OutlinedButton(
                onClick = {
                    refreshing = true
                    scope.launch {
                        val found = withContext(Dispatchers.IO) { Brain.fetchFreeModels() }
                        if (found.isEmpty()) {
                            message = "Could not load the free model list. Check the connection."
                        } else {
                            models = found.joinToString("\n")
                            AppSettings.update { it.copy(openRouterModels = models) }
                            message = "Loaded ${found.size} free, tool-capable models."
                        }
                        refreshing = false
                    }
                },
                enabled = !refreshing
            ) { Text(if (refreshing) "Refreshing…" else "Refresh free models") }
        }
        OutlinedButton(
            onClick = {
                scope.launch {
                    val q = withContext(Dispatchers.IO) { Brain.freeQuota() }
                    quota = if (q == null) {
                        "Could not read the quota. Check the key and connection."
                    } else {
                        "Free requests today: ${q.remaining} left of ${q.limit} " +
                            "(${q.used} used). Resets at 00:00 UTC."
                    }
                }
            }
        ) { Text("Check free quota") }
        Text(
            "OpenRouter's free tier is about 50 requests a day for the whole account. " +
                "Extra free models keep July working when one model is busy or retired; " +
                "they do not raise the daily cap. Only ids ending in :free are ever sent, " +
                "so July cannot spend money.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (quota.isNotBlank()) {
            Text(
                quota,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.contains("Connected") || message.contains("saved") ||
                    message.contains("Saved") || message.contains("Loaded")
                ) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (saved) {
            Text(
                "Free requests are counted per day; July spends one only when you speak.",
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
        subtitle = "A free Google AI Studio key. OpenRouter keys do not work here. " +
            "July uses Gemini only after OpenRouter fails."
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
                "Free AI Studio quota is separate from OpenRouter's daily limit.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ProviderCard(
    id: String,
    title: String,
    model: String,
    onModel: (String) -> Unit
) {
    val spec = ApiKeys.spec(id)
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(ApiKeys.has(id) || ApiKeys.source(id) != "none") }
    val scope = rememberCoroutineScope()
    val preferred = AppSettings.state.collectAsState().value.brainProvider == id

    SectionCard(
        title = title + if (preferred) "  ·  preferred" else "",
        subtitle = "Key status: ${ApiKeys.source(id)}"
    ) {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text(spec?.label ?: "API key") },
            placeholder = { Text(spec?.hint ?: "Paste the key", style = MaterialTheme.typography.bodySmall) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                message = when {
                    keyInput.isBlank() -> "Paste a key first."
                    ApiKeys.save(id, keyInput) -> {
                        keyInput = ""
                        saved = true
                        "Key saved encrypted on this phone."
                    }
                    else -> "Could not save the key."
                }
            }) { Text("Save key") }
            OutlinedButton(onClick = {
                ApiKeys.clear(id)
                saved = false
                message = "Key forgotten."
            }) { Text("Forget") }
            OutlinedButton(
                onClick = {
                    testing = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { Brain.probe(id) }
                        message = result
                        testing = false
                    }
                },
                enabled = !testing
            ) { Text(if (testing) "Testing…" else "Test") }
        }
        OutlinedTextField(
            value = model,
            onValueChange = onModel,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Model id") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (message.contains("Connected") || message.contains("saved"))
                    MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (saved) {
            Text(
                "Free tier — July spends a request only when you speak.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SarvamKeyRow() {
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    SectionCard(title = "Sarvam API key") {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("Sarvam subscription key") },
            placeholder = { Text("From dashboard.sarvam.ai", style = MaterialTheme.typography.bodySmall) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                message = when {
                    keyInput.isBlank() -> "Paste the key first."
                    ApiKeys.save("sarvam", keyInput) -> {
                        keyInput = ""
                        SarvamVoice.reset()
                        "Saved encrypted on this phone."
                    }
                    else -> "Could not save the key."
                }
            }) { Text("Save") }
            OutlinedButton(onClick = {
                ApiKeys.clear("sarvam")
                SarvamVoice.reset()
                message = "Sarvam key forgotten."
            }) { Text("Forget") }
        }
        Text(
            "Signup credit is one-time (₹100, never expires). July also falls back " +
                "to the phone voice when credits, network or the daily limit run out.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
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

private fun testSarvam(context: Context, lang: String) {
    runCatching {
        context.startService(
            Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_TEST_SARVAM)
                .putExtra(AssistantService.EXTRA_VOICE_LANG, lang)
        )
    }
}
