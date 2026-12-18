package com.july.assistant.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.july.assistant.AppSettings
import com.july.assistant.AssistantState
import com.july.assistant.AuditLog
import com.july.assistant.Brain
import com.july.assistant.BrainState
import com.july.assistant.ui.components.JarvisVisualizer

@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    running: Boolean,
    modelsReady: Boolean,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onInterrupt: () -> Unit,
    onOpenChats: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val status by AssistantState.status.collectAsState()
    val heard by AssistantState.lastHeard.collectAsState()
    val hearing by AssistantState.hearing.collectAsState()
    val activity by AssistantState.activity.collectAsState()
    val audioLevel by AssistantState.audioLevel.collectAsState()
    val error by AssistantState.error.collectAsState()
    val ttsWarning by AssistantState.ttsWarning.collectAsState()
    val settings by AppSettings.state.collectAsState()
    val log by AuditLog.entries.collectAsState()
    val brainProvider by BrainState.lastProvider.collectAsState()
    val brainError by BrainState.lastError.collectAsState()
    val providers = Brain.providerOrder()

    val conversation = log.filter { it.kind == "heard" || it.kind == "july" }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp, end = 16.dp, top = 16.dp, bottom = 28.dp
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    modifier = Modifier.size(44.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            "J",
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "July",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Personal voice assistant",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(if (running) "Live" else "Off", running)
            }
        }

        item {
            HeroCard(
                running = running,
                hearing = hearing,
                status = status,
                heard = heard,
                activity = activity,
                audioLevel = audioLevel,
                onStart = onStart,
                onStop = onStop,
                onInterrupt = onInterrupt
            )
        }

        if (error != null || ttsWarning != null) {
            item {
                SectionCard(title = "Needs attention") {
                    error?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    ttsWarning?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusPill(if (modelsReady) "Assistant ready" else "Starting", modelsReady)
                StatusPill(
                    if (accessibilityEnabled) "Accessibility" else "Accessibility off",
                    accessibilityEnabled
                )
                StatusPill(
                    if (notificationAccess) "Notifications" else "Notifications off",
                    notificationAccess
                )
                StatusPill(
                    if (providers.isEmpty()) "No cloud key" else "${providers.size} providers",
                    providers.isNotEmpty()
                )
            }
        }

        item {
            SectionCard(
                title = "Universal brain",
                subtitle = if (providers.isEmpty()) {
                    "Add any API key in Settings — OpenAI, Anthropic, Gemini or any compatible host."
                } else {
                    "One BYOK slot, three wire formats. Any model you type, with automatic fallback."
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "1. " + Brain.labelFor("brain"),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (providers.isEmpty()) "no key" else Brain.modelFor("brain"),
                        modifier = Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "2. Speech-to-text",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (settings.sttProvider == "whisper") settings.sttModel else "Android speech",
                        modifier = Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "3. Voice output",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        when (settings.ttsProvider) {
                            "openai" -> settings.ttsModel + " · " + settings.ttsVoice
                            "system" -> "Android voice"
                            else -> "Sherpa-ONNX"
                        },
                        modifier = Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Offline fallback",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Cloud speech",
                        modifier = Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (brainError.isNotBlank()) {
                    Text(
                        brainError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    "Active now: " + Brain.activeLine(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenSettings) { Text("Manage slots") }
                    OutlinedButton(onClick = onOpenChats) { Text("History") }
                }
            }
        }

        item {
            SectionCard(title = "Try saying") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "Message Krishna on WhatsApp saying I'll be late",
                        "Call Amma",
                        "Fill the form from this group",
                        "Set an alarm for 7:30",
                        "Navigate to the nearest petrol pump",
                        "Turn on the torch"
                    ).forEach { phrase ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                phrase,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    glyph = "✆",
                    title = "Calls",
                    body = "Announces first, asks when a name is ambiguous, understands spelling."
                )
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    glyph = "✉",
                    title = "Messages",
                    body = "WhatsApp, SMS, Instagram and more — always confirmed before sending."
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    glyph = "▤",
                    title = "Forms",
                    body = "Opens a shared link, asks which profile, fills the rest, then submits."
                )
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    glyph = "◎",
                    title = "Phone control",
                    body = "Apps, alarms, maps, music, torch, volume and Do Not Disturb."
                )
            }
        }

        item {
            SectionCard(
                title = "Recent",
                subtitle = if (conversation.isEmpty()) "Nothing yet. Start listening and talk normally." else null
            ) {
                conversation.takeLast(4).reversed().forEach { entry ->
                    Text(
                        (if (entry.kind == "heard") "You  " else "July  ") + entry.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (entry.kind == "heard") MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (conversation.isNotEmpty()) {
                    TextButton(onClick = onOpenChats) { Text("Open full conversation") }
                }
            }
        }

        item {
            Text(
                "July never enters passwords, PINs, OTPs or card details and never touches " +
                    "payment or banking apps. Only the recognised command text leaves the phone, " +
                    "and only when the cloud brain is on.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HeroCard(
    running: Boolean,
    hearing: Boolean,
    status: String,
    heard: String,
    activity: String,
    audioLevel: Float,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onInterrupt: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            scheme.primary,
                            scheme.primary.copy(alpha = 0.82f),
                            scheme.secondary.copy(alpha = 0.9f)
                        )
                    )
                )
                .padding(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (hearing) "LISTENING" else if (running) "READY" else "PAUSED",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White.copy(alpha = 0.85f)
                )
                JarvisVisualizer(
                    activity = activity,
                    audioLevel = audioLevel,
                    modifier = Modifier
                        .size(132.dp)
                        .align(Alignment.CenterHorizontally)
                )
                Text(
                    when {
                        hearing -> "I'm listening, sir."
                        !running -> "July is resting."
                        else -> "At your service, sir."
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    if (heard.isNotBlank()) "\"$heard\"" else status,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.86f),
                    maxLines = 2
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        onClick = if (running) onInterrupt else onStart,
                        shape = CircleShape,
                        color = Color.White,
                        modifier = Modifier.size(62.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                if (running) "■" else "●",
                                fontSize = 24.sp,
                                color = scheme.primary
                            )
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (running) "Tap to interrupt" else "Tap to talk",
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            if (running) "Cut July off mid-sentence, sir."
                            else "Start a conversation, sir.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.82f)
                        )
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = running,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("Stop", color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun CapabilityCard(
    modifier: Modifier,
    glyph: String,
    title: String,
    body: String
) {
    SectionCard(modifier = modifier) {
        Text(glyph, fontSize = 22.sp, color = MaterialTheme.colorScheme.secondary)
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
