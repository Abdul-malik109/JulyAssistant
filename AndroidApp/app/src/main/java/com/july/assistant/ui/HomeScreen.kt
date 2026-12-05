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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.july.assistant.AppSettings
import com.july.assistant.AssistantState
import com.july.assistant.AuditLog
import com.july.assistant.Brain
import com.july.assistant.BrainState

@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    running: Boolean,
    modelsReady: Boolean,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenChats: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val status by AssistantState.status.collectAsState()
    val heard by AssistantState.lastHeard.collectAsState()
    val hearing by AssistantState.hearing.collectAsState()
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
            start = 20.dp, end = 20.dp, top = 16.dp, bottom = 28.dp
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
                onStart = onStart,
                onStop = onStop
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
                StatusPill(if (modelsReady) "On-device model" else "Model loading", modelsReady)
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
                title = "Brain",
                subtitle = if (providers.isEmpty()) {
                    "Add a free API key in Settings to understand natural speech and Tamil."
                } else {
                    "Free providers, tried in order. When one hits its limit, July moves to the next."
                }
            ) {
                providers.forEachIndexed { index, id ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${index + 1}. ${Brain.labelFor(id)}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            when {
                                settings.brainProvider == id -> "preferred"
                                brainProvider == Brain.labelFor(id) -> "used last"
                                id == "groq" -> "${Brain.groqModels().size} models"
                                id == "gemini" -> "${Brain.geminiModels().size} models"
                                else -> Brain.modelFor(id)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${providers.size + 1}. On-device model",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "offline fallback",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (brainError.isNotBlank()) {
                    Text(
                        brainError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenSettings) { Text("Manage keys") }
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
    onStart: () -> Unit,
    onStop: () -> Unit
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
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onStart,
                        enabled = !running,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(if (running) "Listening" else "Start listening")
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
