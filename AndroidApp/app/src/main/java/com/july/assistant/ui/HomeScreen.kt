package com.july.assistant.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.july.assistant.AppSettings
import com.july.assistant.AssistantState
import com.july.assistant.BrainState
import com.july.assistant.PillState
import com.july.assistant.R
import com.july.assistant.ui.theme.BronzeGlow
import com.july.assistant.ui.theme.CrimsonSoft
import com.july.assistant.ui.theme.GlassRimBottom
import com.july.assistant.ui.theme.GlassRimTop
import com.july.assistant.ui.theme.Obsidian
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary
import com.july.assistant.ui.theme.TextSecondary
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    running: Boolean,
    modelsReady: Boolean,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onInterrupt: () -> Unit
) {
    val status by AssistantState.status.collectAsState()
    val heard by AssistantState.lastHeard.collectAsState()
    val hearing by AssistantState.hearing.collectAsState()
    val activity by AssistantState.activity.collectAsState()
    val error by AssistantState.error.collectAsState()
    val ttsWarning by AssistantState.ttsWarning.collectAsState()
    val pillState by AssistantState.pillState.collectAsState()
    val brainError by BrainState.lastError.collectAsState()
    // Observe settings so slot changes refresh the screen if needed.
    val settings by AppSettings.state.collectAsState()

    val pillLabel = when {
        !running -> "Off"
        pillState == PillState.SLEEP -> "Sleeping"
        pillState == PillState.PAUSED -> "Paused"
        else -> "Live"
    }
    val pillTone = when {
        !running -> GlassTone.Neutral
        pillState == PillState.SLEEP -> GlassTone.Neutral
        pillState == PillState.PAUSED -> GlassTone.Danger
        else -> GlassTone.Ready
    }
    val listening = running && (hearing || activity == "listening") &&
        pillState == PillState.LIVE
    val active = running && pillState == PillState.LIVE && activity != "idle"

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.06f))
                        .border(1.dp, Sage.copy(alpha = 0.32f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(R.drawable.app_logo),
                        contentDescription = "July logo",
                        modifier = Modifier.size(34.dp)
                    )
                }
                Text(
                    "July",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                GlassStatusPill(pillLabel, tone = pillTone)
            }
        }

        item {
            HeroCard(
                running = running,
                listening = listening,
                active = active,
                pillState = pillState,
                status = status,
                heard = heard,
                error = null,
                onStart = onStart,
                onStop = onStop,
                onInterrupt = onInterrupt
            )
        }

        if (error != null || ttsWarning != null || brainError.isNotBlank()) {
            item {
                GlassCard(contentPadding = PaddingValues(16.dp)) {
                    Text(
                        "Needs attention",
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary
                    )
                    error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = CrimsonSoft)
                    }
                    ttsWarning?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = CrimsonSoft)
                    }
                    if (brainError.isNotBlank()) {
                        Text(
                            brainError,
                            style = MaterialTheme.typography.bodySmall,
                            color = CrimsonSoft
                        )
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
                    icon = JulyIcon.Calls,
                    title = "Calls",
                    body = "Announces first, asks when a name is ambiguous, understands spelling."
                )
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    icon = JulyIcon.Messages,
                    title = "Messages",
                    body = "WhatsApp, SMS and social apps, with a confirmation before sending."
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
                    icon = JulyIcon.Forms,
                    title = "Forms",
                    body = "Opens a shared link, picks a saved profile and fills the fields."
                )
                CapabilityCard(
                    modifier = Modifier.weight(1f),
                    icon = JulyIcon.Controls,
                    title = "Controls",
                    body = "Apps, alarms, maps, music, torch, volume and Do Not Disturb."
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.045f))
                    .border(
                        1.dp,
                        Brush.verticalGradient(listOf(GlassRimTop, GlassRimBottom)),
                        RoundedCornerShape(18.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LineIcon(JulyIcon.Talk, tint = Sage, modifier = Modifier.size(17.dp))
                Text(
                    "Try saying: Message Arun on WhatsApp",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1
                )
            }
        }

        if (!modelsReady && running) {
            item {
                Text(
                    "Preparing speech and brain…",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        }

        if (!accessibilityEnabled || !notificationAccess) {
            item {
                Text(
                    "Accessibility and notification access can be enabled in Settings → " +
                        "Permissions & Service.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun HeroCard(
    running: Boolean,
    listening: Boolean,
    active: Boolean,
    pillState: PillState,
    status: String,
    heard: String,
    error: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onInterrupt: () -> Unit
) {
    val heading = when {
        !running -> "July is off"
        pillState == PillState.SLEEP -> "July is sleeping"
        pillState == PillState.PAUSED -> "July is paused"
        listening -> "Listening"
        else -> "July is ready"
    }
    val subtitle = when {
        !running -> "Start July to talk or give a command."
        pillState == PillState.SLEEP -> "Double-tap the floating pill to wake July."
        pillState == PillState.PAUSED -> "Tap the floating pill to resume."
        heard.isNotBlank() -> "“$heard”"
        status.isNotBlank() && status != "Stopped" -> status
        else -> "Tap to talk, or use the floating pill from any app."
    }
    val orbActive = running && pillState == PillState.LIVE &&
        (listening || active)

    GlassCard(
        shape = RoundedCornerShape(28.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OrbRing(
                active = orbActive,
                listening = listening,
                paused = !running || pillState == PillState.PAUSED,
                sleeping = pillState == PillState.SLEEP,
                modifier = Modifier.size(148.dp)
            )
            Text(
                heading,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
                textAlign = TextAlign.Center
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
                textAlign = TextAlign.Center,
                maxLines = 3
            )
            Row(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassButton(
                    text = if (running) "Interrupt" else "Tap to talk",
                    onClick = { if (running) onInterrupt() else onStart() },
                    primary = true
                )
                GlassButton(
                    text = "Stop",
                    onClick = onStop,
                    primary = false,
                    enabled = running,
                    danger = running
                )
            }
            if (error != null) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = CrimsonSoft,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun OrbRing(
    active: Boolean,
    listening: Boolean,
    paused: Boolean,
    sleeping: Boolean,
    modifier: Modifier = Modifier
) {
    val phase = if (active) {
        val transition = rememberInfiniteTransition(label = "orb")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(2600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "orbPhase"
        )
        value
    } else {
        0f
    }
    val core = when {
        sleeping -> TextMuted.copy(alpha = 0.35f)
        paused -> TextMuted
        else -> Sage
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val center = Offset(w / 2f, h / 2f)
        val r = size.minDimension / 2f

        // Soft ambient core, calm and low-contrast.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    (if (listening) Sage else BronzeGlow).copy(alpha = if (active) 0.30f else 0.16f),
                    Color.Transparent
                ),
                center = center,
                radius = r * 0.92f
            ),
            radius = r * 0.92f,
            center = center
        )

        // Outer hairline ring.
        drawCircle(
            color = Color.White.copy(alpha = 0.10f),
            radius = r * 0.80f,
            center = center,
            style = Stroke(width = 1.dp.toPx())
        )
        // Inner glass ring.
        drawCircle(
            color = Color.White.copy(alpha = 0.07f),
            radius = r * 0.60f,
            center = center,
            style = Stroke(width = 1.dp.toPx())
        )

        if (active) {
            // Two slow breathing arcs.
            for (i in 0..1) {
                val p = (phase + i * 0.5f) % 1f
                val angle = p * 360f
                drawArc(
                    color = (if (listening) Sage else Sage.copy(alpha = 0.75f))
                        .copy(alpha = (1f - p) * 0.55f + 0.12f),
                    startAngle = angle,
                    sweepAngle = 76f,
                    useCenter = false,
                    topLeft = Offset(center.x - r * 0.80f, center.y - r * 0.80f),
                    size = androidx.compose.ui.geometry.Size(r * 1.60f, r * 1.60f),
                    style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                )
            }
            // Small listening pulse ticks.
            if (listening) {
                val ticks = 24
                for (i in 0 until ticks) {
                    val a = (i.toFloat() / ticks) * 2f * PI.toFloat() + phase * 2f * PI.toFloat()
                    val len = r * (0.05f + 0.04f * sin(a * 2f).toFloat())
                    val start = Offset(
                        center.x + cos(a) * r * 0.66f,
                        center.y + sin(a) * r * 0.66f
                    )
                    val end = Offset(
                        center.x + cos(a) * (r * 0.66f + len),
                        center.y + sin(a) * (r * 0.66f + len)
                    )
                    drawLine(
                        color = Sage.copy(alpha = 0.55f),
                        start = start,
                        end = end,
                        strokeWidth = 1.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }

        // Inner orb disc.
        drawCircle(
            brush = Brush.verticalGradient(
                listOf(Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.035f)),
                startY = center.y - r * 0.42f,
                endY = center.y + r * 0.42f
            ),
            radius = r * 0.42f,
            center = center
        )
        drawCircle(
            color = core.copy(alpha = if (sleeping) 0.5f else 0.9f),
            radius = r * 0.10f,
            center = center
        )
        if (sleeping) {
            drawLine(
                color = TextMuted.copy(alpha = 0.7f),
                start = Offset(center.x - r * 0.08f, center.y),
                end = Offset(center.x + r * 0.08f, center.y),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun CapabilityCard(
    modifier: Modifier,
    icon: JulyIcon,
    title: String,
    body: String
) {
    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(15.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Color.White.copy(alpha = 0.055f))
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, tint = TextPrimary.copy(alpha = 0.9f), modifier = Modifier.size(18.dp))
        }
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
            color = TextPrimary
        )
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted,
            maxLines = 3
        )
    }
}
