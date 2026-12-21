package com.july.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.july.assistant.ApiFormat
import com.july.assistant.ApiKeys
import com.july.assistant.AppSettings
import com.july.assistant.Brain
import com.july.assistant.GroqStt
import com.july.assistant.JevClient
import com.july.assistant.VoiceOutput
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun resultColor(message: String) =
    if (message.contains("Connected") || message.contains("saved") ||
        message.contains("Saved") || message.contains("reset")
    ) Sage else TextMuted

@Composable
fun BrainSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var format by remember { mutableStateOf(settings.brainFormat) }
    var base by remember { mutableStateOf(settings.brainBaseUrl) }
    var model by remember { mutableStateOf(settings.brainModel) }
    var fallbacks by remember { mutableStateOf(settings.brainFallbackModels) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    GlassCard(
        contentPadding = PaddingValues(16.dp)
    ) {
        Text(
            "Slot 1 · Brain (LLM)",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Any provider, three wire formats. Paste a key and July detects the format " +
                "and base URL. Key status: ${ApiKeys.source("brain")}",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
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
            placeholder = {
                Text(
                    "gsk_… / sk-ant-… / AIza… / sk-…",
                    style = MaterialTheme.typography.bodySmall
                )
            }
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
            GlassButton(
                text = "Save slot",
                onClick = {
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
                }
            )
            GlassButton(
                text = if (testing) "Testing…" else "Test",
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { Brain.probe("brain") }
                        testing = false
                    }
                },
                enabled = !testing,
                primary = false
            )
            GlassButton(
                text = "Forget",
                onClick = {
                    ApiKeys.clear("brain")
                    Brain.forgetDiscovery()
                    message = "Brain key forgotten."
                },
                primary = false,
                danger = true
            )
        }
        Text(
            "Active: ${Brain.activeLine()}",
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(message)
            )
        }
    }
}

@Composable
fun SttSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var provider by remember { mutableStateOf(settings.sttProvider) }
    var useBrain by remember { mutableStateOf(settings.sttUseBrainKey) }
    var base by remember { mutableStateOf(settings.sttBaseUrl) }
    var model by remember { mutableStateOf(settings.sttModel) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Slot 2 · Speech-to-text",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Whisper through any OpenAI-compatible endpoint, or the phone's own recogniser.",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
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
            GlassButton(
                text = "Save slot",
                onClick = {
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
                }
            )
            GlassButton(
                text = if (testing) "Testing…" else "Test",
                onClick = {
                    testing = true
                    scope.launch {
                        message = if (provider == "system") "Using the Android recogniser."
                        else withContext(Dispatchers.IO) { GroqStt.probe() }
                        testing = false
                    }
                },
                enabled = !testing,
                primary = false
            )
            GlassButton(
                text = "Forget",
                onClick = {
                    ApiKeys.clear("stt")
                    message = "STT key forgotten."
                },
                primary = false,
                danger = true
            )
        }
        Text(
            GroqStt.status(context),
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(message)
            )
        }
    }
}

@Composable
fun TtsSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(settings.ttsProvider) }
    var base by remember { mutableStateOf(settings.ttsBaseUrl) }
    var model by remember { mutableStateOf(settings.ttsModel) }
    var voice by remember { mutableStateOf(settings.ttsVoice) }
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Slot 3 · Voice output",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Sherpa-ONNX stays fully offline. Hosted TTS uses any OpenAI-compatible " +
                "/audio/speech endpoint. Android's built-in voice is the final fallback.",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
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
            GlassButton(
                text = "Save slot",
                onClick = {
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
                }
            )
            GlassButton(
                text = if (testing) "Testing…" else "Test",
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
                enabled = !testing,
                primary = false
            )
            GlassButton(
                text = "Forget",
                onClick = {
                    ApiKeys.clear("tts")
                    message = "TTS key forgotten."
                },
                primary = false,
                danger = true
            )
        }
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(message)
            )
        }
    }
}

@Composable
fun SlotHealthCard() {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var brain by remember { mutableStateOf("Not checked yet.") }
    var stt by remember { mutableStateOf("Not checked yet.") }
    var tts by remember { mutableStateOf("Not checked yet.") }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Test All 3 Slots",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Each probe is independent and shows the exact HTTP status and latency.",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
        GlassButton(
            text = if (busy) "Testing all…" else "Test all 3",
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
            },
            enabled = !busy
        )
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
        color = if (result.startsWith("Connected")) Sage else TextMuted
    )
}

@Composable
fun GeminiLiveCard() {
    val settings by AppSettings.state.collectAsState()
    var liveModel by remember { mutableStateOf(settings.geminiLiveModel) }
    var message by remember { mutableStateOf("") }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Gemini Live voice model",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Model used by Real-Time Live Voice. Extended thinking lets the model reason " +
                "before replying; turn it off if your Live model rejects the budget.",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
        OutlinedTextField(
            value = liveModel,
            onValueChange = { liveModel = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Live model id") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassButton(
                text = "Save Live model",
                onClick = {
                    val id = liveModel.trim()
                    AppSettings.update {
                        it.copy(geminiLiveModel = id.ifBlank { Brain.DEFAULT_GEMINI_LIVE })
                    }
                    liveModel = id.ifBlank { Brain.DEFAULT_GEMINI_LIVE }
                    message = "Saved the Live model."
                }
            )
            GlassButton(
                text = "Reset",
                onClick = {
                    liveModel = Brain.DEFAULT_GEMINI_LIVE
                    AppSettings.update {
                        it.copy(geminiLiveModel = Brain.DEFAULT_GEMINI_LIVE)
                    }
                    message = "Live model reset to the default."
                },
                primary = false
            )
        }
        SettingSwitch(
            title = "Extended thinking (Live)",
            subtitle = "Let the Live model reason before speaking.",
            checked = settings.geminiExtendedThinking,
            onChange = { on -> AppSettings.update { it.copy(geminiExtendedThinking = on) } }
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(message)
            )
        }
    }
}

@Composable
fun JevSlotCard() {
    val settings by AppSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var keyInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Visual & Decision Co-Processor",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Optional TypeSafe Jev (jev-${JevClient.VERSION}) engine. Powers visual UI " +
                "coordinate fallback, screen safety scoring and contact disambiguation. " +
                "Key status: ${ApiKeys.source("jev")}",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = { Text("Jev API key") },
            placeholder = {
                Text("Paste your TypeSafe key", style = MaterialTheme.typography.bodySmall)
            }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassButton(
                text = "Save key",
                onClick = {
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
                }
            )
            GlassButton(
                text = if (testing) "Testing…" else "Test key",
                enabled = !testing,
                onClick = {
                    testing = true
                    scope.launch {
                        message = withContext(Dispatchers.IO) { JevClient.probe() }
                        testing = false
                    }
                },
                primary = false
            )
            GlassButton(
                text = "Forget",
                onClick = {
                    ApiKeys.clear("jev")
                    message = "Jev key forgotten."
                },
                primary = false,
                danger = true
            )
        }
        SettingSwitch(
            title = "Use Jev for visual decisions",
            subtitle = "When off, July uses local layout heuristics only.",
            checked = settings.jevEnabled,
            onChange = { on -> AppSettings.update { it.copy(jevEnabled = on) } }
        )
        SettingSwitch(
            title = "Jev screen safety gate",
            subtitle = "Adds a fast TypeSafe Score check before sensitive actions. " +
                "ActionPolicy always remains the final authority.",
            checked = settings.jevSafetyGate,
            onChange = { on -> AppSettings.update { it.copy(jevSafetyGate = on) } }
        )
        Text(
            "Endpoint: ${JevClient.ENDPOINT}",
            style = MaterialTheme.typography.labelSmall,
            color = TextMuted
        )
        if (message.isNotBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(message)
            )
        }
    }
}

@Composable
fun MediaDefaultsCard() {
    val settings by AppSettings.state.collectAsState()
    var app by remember { mutableStateOf(settings.defaultMusicApp) }
    var saved by remember { mutableStateOf(false) }

    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text(
            "Default music app",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Text(
            "Used only when a play command does not name an app. Explicit apps " +
                "(\"on YouTube\", \"on Spotify\") always win.",
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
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
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            GlassButton(
                text = "Save",
                onClick = {
                    AppSettings.update {
                        it.copy(defaultMusicApp = app.trim().ifBlank { "Echo Music" })
                    }
                    saved = true
                }
            )
            if (saved) {
                Text(
                    "Saved.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Sage,
                    modifier = Modifier.padding(start = 2.dp)
                )
            }
        }
    }
}
