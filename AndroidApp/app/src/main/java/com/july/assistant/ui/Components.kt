package com.july.assistant.ui

import android.os.Build
import android.os.PowerManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.july.assistant.ui.theme.BronzeGlow
import com.july.assistant.ui.theme.CrimsonSoft
import com.july.assistant.ui.theme.GlassBottom
import com.july.assistant.ui.theme.GlassRimBottom
import com.july.assistant.ui.theme.GlassRimTop
import com.july.assistant.ui.theme.GlassTop
import com.july.assistant.ui.theme.Obsidian
import com.july.assistant.ui.theme.ObsidianTint
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.SageGlow
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary

/** Full-screen obsidian canvas with two static ambient glows. */
@Composable
fun GlassBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Obsidian)
    ) {
        AmbientBackdrop(Modifier.matchParentSize())
        content()
    }
}

@Composable
private fun AmbientBackdrop(modifier: Modifier = Modifier) {
    val blur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.softBlur(72f)
    } else {
        Modifier
    }
    Canvas(modifier = modifier.then(blur)) {
        val w = size.width
        val h = size.height
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    BronzeGlow.copy(alpha = 0.42f),
                    BronzeGlow.copy(alpha = 0.14f),
                    Color.Transparent
                ),
                center = Offset(w * 0.08f, h * 0.02f),
                radius = w * 1.05f
            ),
            radius = w * 1.05f,
            center = Offset(w * 0.08f, h * 0.02f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    SageGlow.copy(alpha = 0.20f),
                    SageGlow.copy(alpha = 0.07f),
                    Color.Transparent
                ),
                center = Offset(w * 0.95f, h * 0.88f),
                radius = w * 0.92f
            ),
            radius = w * 0.92f,
            center = Offset(w * 0.95f, h * 0.88f)
        )
    }
}

private fun Modifier.softBlur(radius: Float): Modifier = blur(radius.dp)

/**
 * Returns true only while the screen is resumed and the device is not under
 * moderate-or-higher thermal pressure. Keeps 4 GB RAM phones cool when
 * backgrounded or throttling.
 */
@Composable
fun rememberAnimationsAllowed(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var thermallyOk by remember(context) { mutableStateOf(checkThermalOk(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            val isResumed = event == Lifecycle.Event.ON_RESUME ||
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            resumed = isResumed && event != Lifecycle.Event.ON_PAUSE && event != Lifecycle.Event.ON_STOP
            if (event == Lifecycle.Event.ON_RESUME) {
                thermallyOk = checkThermalOk(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return resumed && thermallyOk
}

private fun checkThermalOk(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    val pm = context.getSystemService(PowerManager::class.java) ?: return true
    return runCatching { pm.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE }
        .getOrDefault(true)
}

/**
 * Subtle press-scale (0.97f) with light haptic feedback on tap. Zero extra
 * allocation when disabled.
 */
@Composable
fun Modifier.glassPressClickable(
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 600f),
        label = "pressScale"
    )
    val haptics = LocalHapticFeedback.current
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = interactionSource,
            indication = androidx.compose.foundation.LocalIndication.current,
            enabled = enabled
        ) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(22.dp),
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.verticalGradient(listOf(GlassTop, GlassBottom))
            )
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(listOf(GlassRimTop, GlassRimBottom)),
                shape = shape
            )
            .padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content
    )
}

@Composable
fun GlassRow(
    icon: JulyIcon,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    trailingText: String? = null,
    trailingTone: GlassTone = GlassTone.Neutral,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null
) {
    val base = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .then(
            if (onClick != null) Modifier.glassPressClickable(onClick = onClick)
            else Modifier
        )
        .padding(horizontal = 10.dp, vertical = 11.dp)
    Row(
        modifier = base,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.055f))
                .border(
                    1.dp,
                    Color.White.copy(alpha = 0.08f),
                    RoundedCornerShape(12.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, tint = TextPrimary.copy(alpha = 0.9f), modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (trailingText != null) {
            GlassStatusPill(trailingText, tone = trailingTone)
        }
        if (showChevron) {
            LineIcon(
                JulyIcon.Chevron,
                tint = TextMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    danger: Boolean = false
) {
    val fill = when {
        !enabled -> Color.White.copy(alpha = 0.04f)
        danger -> CrimsonSoft.copy(alpha = 0.18f)
        primary -> Sage.copy(alpha = 0.20f)
        else -> Color.White.copy(alpha = 0.06f)
    }
    val rim = when {
        !enabled -> Color.White.copy(alpha = 0.06f)
        danger -> CrimsonSoft.copy(alpha = 0.45f)
        primary -> Sage.copy(alpha = 0.55f)
        else -> Color.White.copy(alpha = 0.14f)
    }
    val content = when {
        !enabled -> TextMuted.copy(alpha = 0.6f)
        danger -> CrimsonSoft
        primary -> Sage
        else -> TextPrimary
    }
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(fill)
            .border(1.dp, rim, CircleShape)
            .glassPressClickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

enum class GlassTone { Neutral, Ready, Danger }

@Composable
fun GlassStatusPill(
    text: String,
    modifier: Modifier = Modifier,
    tone: GlassTone = GlassTone.Neutral
) {
    val tint = when (tone) {
        GlassTone.Ready -> Sage
        GlassTone.Danger -> CrimsonSoft
        GlassTone.Neutral -> TextMuted
    }
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.12f))
            .border(1.dp, tint.copy(alpha = 0.35f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Canvas(Modifier.size(5.dp)) {
            drawCircle(color = tint, radius = size.minDimension / 2f)
        }
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (tone == GlassTone.Neutral) TextPrimary.copy(alpha = 0.85f) else tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun GlassBottomBar(
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val items = listOf(
        Triple("Home", JulyIcon.Home, 0),
        Triple("People", JulyIcon.People, 1),
        Triple("Settings", JulyIcon.Settings, 2)
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 10.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xF2141416), Color(0xED0E0E0F))
                )
            )
            .border(
                1.dp,
                Brush.verticalGradient(listOf(GlassRimTop, GlassRimBottom)),
                RoundedCornerShape(24.dp)
            )
            .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEach { (label, icon, index) ->
            val active = selected == index
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onSelect(index) }
                    .padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                LineIcon(
                    icon,
                    tint = if (active) Sage else TextMuted,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) Sage else TextMuted,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) TextPrimary else TextMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Sage,
                checkedTrackColor = Sage.copy(alpha = 0.26f),
                checkedBorderColor = Sage.copy(alpha = 0.55f),
                uncheckedThumbColor = TextMuted,
                uncheckedTrackColor = Color.White.copy(alpha = 0.06f),
                uncheckedBorderColor = Color.White.copy(alpha = 0.14f)
            )
        )
    }
}

@Composable
fun ScreenHeader(eyebrow: String, title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            eyebrow.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = Sage
        )
        Text(
            title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = TextMuted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun InfoRow(label: String, value: String, mono: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            value,
            modifier = Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = TextMuted,
        modifier = Modifier.padding(top = 6.dp, bottom = 1.dp)
    )
}

@Composable
fun SoftDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .background(Color.White.copy(alpha = 0.065f))
            .padding(top = 1.dp)
    )
}

// ---------------------------------------------------------------------------
// Crisp line icons drawn with Canvas. No icon font, no emoji, no extra library.
// ---------------------------------------------------------------------------

enum class JulyIcon {
    Home, People, Settings, Calls, Messages, Forms, Controls,
    Chevron, Back, Lock, Key, Shield, Mic, Apps, Vision, Voice, Info,
    Check, Stop, Talk
}

@Composable
fun LineIcon(
    icon: JulyIcon,
    modifier: Modifier = Modifier,
    tint: Color = TextPrimary
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(
            width = (w * 0.072f).coerceAtLeast(1.1f),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        fun p(x: Float, y: Float) = Offset(w * x, h * y)
        fun path(block: Path.() -> Unit) = Path().apply(block)
        when (icon) {
            JulyIcon.Home -> drawPath(
                path {
                    moveTo(w * 0.14f, h * 0.46f)
                    lineTo(w * 0.5f, h * 0.15f)
                    lineTo(w * 0.86f, h * 0.46f)
                    lineTo(w * 0.86f, h * 0.85f)
                    lineTo(w * 0.60f, h * 0.85f)
                    lineTo(w * 0.60f, h * 0.60f)
                    lineTo(w * 0.40f, h * 0.60f)
                    lineTo(w * 0.40f, h * 0.85f)
                    lineTo(w * 0.14f, h * 0.85f)
                    close()
                },
                color = tint,
                style = stroke
            )
            JulyIcon.People -> {
                drawCircle(tint, radius = w * 0.13f, center = p(0.36f, 0.36f), style = stroke)
                drawCircle(tint, radius = w * 0.10f, center = p(0.70f, 0.40f), style = stroke)
                drawArc(
                    color = tint,
                    startAngle = 200f,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = p(0.10f, 0.48f),
                    size = androidx.compose.ui.geometry.Size(w * 0.52f, h * 0.42f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = 205f,
                    sweepAngle = 130f,
                    useCenter = false,
                    topLeft = p(0.55f, 0.52f),
                    size = androidx.compose.ui.geometry.Size(w * 0.34f, h * 0.32f),
                    style = stroke
                )
            }
            JulyIcon.Settings -> {
                listOf(0.34f to 0.66f, 0.56f to 0.38f, 0.76f to 0.60f).forEach { (y, knob) ->
                    drawLine(tint, p(0.16f, y), p(0.84f, y), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawCircle(tint, radius = w * 0.075f, center = p(knob, y), style = stroke)
                }
            }
            JulyIcon.Calls -> drawPath(
                path {
                    moveTo(w * 0.24f, h * 0.16f)
                    lineTo(w * 0.38f, h * 0.16f)
                    lineTo(w * 0.45f, h * 0.34f)
                    lineTo(w * 0.35f, h * 0.44f)
                    cubicTo(
                        w * 0.43f, h * 0.59f, w * 0.59f, h * 0.72f,
                        w * 0.70f, h * 0.75f
                    )
                    lineTo(w * 0.78f, h * 0.63f)
                    lineTo(w * 0.88f, h * 0.70f)
                    lineTo(w * 0.88f, h * 0.83f)
                    cubicTo(
                        w * 0.88f, h * 0.89f, w * 0.83f, h * 0.92f,
                        w * 0.76f, h * 0.91f
                    )
                    cubicTo(
                        w * 0.45f, h * 0.85f, w * 0.15f, h * 0.55f,
                        w * 0.10f, h * 0.24f
                    )
                    cubicTo(
                        w * 0.09f, h * 0.18f, w * 0.13f, h * 0.15f,
                        w * 0.24f, h * 0.16f
                    )
                    close()
                },
                color = tint,
                style = stroke
            )
            JulyIcon.Messages -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.12f, 0.18f),
                    size = androidx.compose.ui.geometry.Size(w * 0.76f, h * 0.54f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f),
                    style = stroke
                )
                drawPath(
                    path {
                        moveTo(w * 0.30f, h * 0.72f)
                        lineTo(w * 0.26f, h * 0.88f)
                        lineTo(w * 0.46f, h * 0.72f)
                    },
                    color = tint,
                    style = stroke
                )
                drawLine(tint, p(0.28f, 0.38f), p(0.72f, 0.38f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.28f, 0.52f), p(0.58f, 0.52f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Forms -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.20f, h * 0.12f),
                    size = androidx.compose.ui.geometry.Size(w * 0.60f, h * 0.76f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.09f),
                    style = stroke
                )
                listOf(0.34f, 0.50f, 0.66f).forEach { y ->
                    drawLine(tint, p(0.33f, y), p(0.67f, y), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
            }
            JulyIcon.Controls -> {
                drawCircle(tint, radius = w * 0.24f, center = p(0.5f, 0.5f), style = stroke)
                drawLine(tint, p(0.5f, 0.18f), p(0.5f, 0.32f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.5f, 0.68f), p(0.5f, 0.82f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.18f, 0.5f), p(0.32f, 0.5f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.68f, 0.5f), p(0.82f, 0.5f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Chevron -> {
                drawLine(tint, p(0.40f, 0.24f), p(0.64f, 0.50f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.64f, 0.50f), p(0.40f, 0.76f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Back -> {
                drawLine(tint, p(0.62f, 0.22f), p(0.36f, 0.50f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.36f, 0.50f), p(0.62f, 0.78f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Lock -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.22f, h * 0.44f),
                    size = androidx.compose.ui.geometry.Size(w * 0.56f, h * 0.42f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.08f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = p(0.32f, h * 0.18f),
                    size = androidx.compose.ui.geometry.Size(w * 0.36f, h * 0.42f),
                    style = stroke
                )
                drawCircle(tint, radius = w * 0.045f, center = p(0.5f, 0.63f))
            }
            JulyIcon.Key -> {
                drawCircle(tint, radius = w * 0.15f, center = p(0.34f, 0.38f), style = stroke)
                drawLine(tint, p(0.45f, 0.49f), p(0.84f, 0.84f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.68f, 0.72f), p(0.78f, 0.62f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.76f, 0.80f), p(0.85f, 0.71f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Shield -> drawPath(
                path {
                    moveTo(w * 0.5f, h * 0.10f)
                    lineTo(w * 0.82f, h * 0.24f)
                    lineTo(w * 0.78f, h * 0.63f)
                    cubicTo(w * 0.72f, h * 0.80f, w * 0.60f, h * 0.88f, w * 0.5f, h * 0.92f)
                    cubicTo(w * 0.40f, h * 0.88f, w * 0.28f, h * 0.80f, w * 0.22f, h * 0.63f)
                    lineTo(w * 0.18f, h * 0.24f)
                    close()
                },
                color = tint,
                style = stroke
            )
            JulyIcon.Mic -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.36f, h * 0.12f),
                    size = androidx.compose.ui.geometry.Size(w * 0.28f, h * 0.46f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = p(0.25f, h * 0.34f),
                    size = androidx.compose.ui.geometry.Size(w * 0.50f, h * 0.42f),
                    style = stroke
                )
                drawLine(tint, p(0.5f, 0.76f), p(0.5f, 0.88f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Apps -> {
                listOf(0.16f to 0.16f, 0.56f to 0.16f, 0.16f to 0.56f, 0.56f to 0.56f).forEach {
                    drawRoundRect(
                        color = tint,
                        topLeft = p(it.first, it.second),
                        size = androidx.compose.ui.geometry.Size(w * 0.28f, h * 0.28f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.07f),
                        style = stroke
                    )
                }
            }
            JulyIcon.Vision -> {
                drawPath(
                    path {
                        moveTo(w * 0.08f, h * 0.5f)
                        cubicTo(w * 0.28f, h * 0.20f, w * 0.72f, h * 0.20f, w * 0.92f, h * 0.5f)
                        cubicTo(w * 0.72f, h * 0.80f, w * 0.28f, h * 0.80f, w * 0.08f, h * 0.5f)
                        close()
                    },
                    color = tint,
                    style = stroke
                )
                drawCircle(tint, radius = w * 0.12f, center = p(0.5f, 0.5f), style = stroke)
            }
            JulyIcon.Voice -> {
                drawPath(
                    path {
                        moveTo(w * 0.14f, h * 0.40f)
                        lineTo(w * 0.30f, h * 0.40f)
                        lineTo(w * 0.52f, h * 0.20f)
                        lineTo(w * 0.52f, h * 0.80f)
                        lineTo(w * 0.30f, h * 0.60f)
                        lineTo(w * 0.14f, h * 0.60f)
                        close()
                    },
                    color = tint,
                    style = stroke
                )
                drawArc(
                    color = tint, startAngle = -55f, sweepAngle = 110f, useCenter = false,
                    topLeft = p(0.45f, 0.28f),
                    size = androidx.compose.ui.geometry.Size(w * 0.30f, h * 0.44f),
                    style = stroke
                )
                drawArc(
                    color = tint, startAngle = -55f, sweepAngle = 110f, useCenter = false,
                    topLeft = p(0.55f, 0.16f),
                    size = androidx.compose.ui.geometry.Size(w * 0.34f, h * 0.68f),
                    style = stroke
                )
            }
            JulyIcon.Info -> {
                drawCircle(tint, radius = w * 0.36f, center = p(0.5f, 0.5f), style = stroke)
                drawLine(tint, p(0.5f, 0.44f), p(0.5f, 0.70f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.045f, center = p(0.5f, 0.30f))
            }
            JulyIcon.Check -> {
                drawLine(tint, p(0.20f, 0.52f), p(0.42f, 0.72f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.42f, 0.72f), p(0.80f, 0.28f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            JulyIcon.Stop -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.28f, 0.28f),
                    size = androidx.compose.ui.geometry.Size(w * 0.44f, h * 0.44f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.06f),
                    style = Stroke(width = stroke.width * 1.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            JulyIcon.Talk -> {
                drawCircle(tint, radius = w * 0.35f, center = p(0.5f, 0.5f), style = stroke)
                drawLine(tint, p(0.35f, 0.42f), p(0.55f, 0.42f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(0.35f, 0.58f), p(0.65f, 0.58f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
        }
    }
}
