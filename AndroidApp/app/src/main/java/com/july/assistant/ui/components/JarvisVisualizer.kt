package com.july.assistant.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val Cyan = Color(0xFF39D7FF)
private val Gold = Color(0xFFFFC44D)
private val Deep = Color(0xFF0A1A24)

/**
 * Jarvis Aurora orb: a soft radial glow, concentric rings and a radial bar
 * spectrum. It animates only while July is listening/thinking/speaking; idle
 * renders one static frame, so a 4 GB phone spends nothing on it.
 */
@Composable
fun JarvisVisualizer(
    activity: String,
    audioLevel: Float,
    modifier: Modifier = Modifier
) {
    val active = activity == "listening" || activity == "thinking" ||
        activity == "speaking" || activity == "confirm"
    if (active) {
        val transition = rememberInfiniteTransition(label = "jarvis")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(2200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "phase"
        )
        Canvas(modifier = modifier) {
            drawAurora(phase, audioLevel.coerceIn(0f, 1f), activity)
        }
    } else {
        Canvas(modifier = modifier) {
            drawAurora(0f, 0f, "idle")
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAurora(
    phase: Float,
    audio: Float,
    activity: String
) {
    val r = size.minDimension / 2f
    val center = Offset(size.width / 2f, size.height / 2f)
    val thinking = activity == "thinking" || activity == "confirm"
    val speaking = activity == "speaking"
    val listening = activity == "listening"
    val live = if (listening) audio else if (thinking || speaking) {
        0.35f + 0.25f * sin(phase * 2f * PI).toFloat()
    } else {
        0f
    }

    // Soft aurora core.
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Cyan.copy(alpha = 0.38f + 0.18f * live),
                Gold.copy(alpha = 0.16f + 0.14f * live),
                Deep.copy(alpha = 0.05f),
                Color.Transparent
            ),
            center = center,
            radius = r
        ),
        radius = r,
        center = center
    )

    // Two breathing rings.
    val ringPhase = if (activity == "idle") 0f else phase
    for (i in 0..1) {
        val p = (ringPhase + i * 0.5f) % 1f
        drawCircle(
            color = lerp(Cyan, Gold, p).copy(alpha = (1f - p) * 0.55f),
            radius = r * (0.35f + 0.55f * p),
            center = center,
            style = Stroke(width = 1.6.dp.toPx())
        )
    }

    // Radial spectrum.
    val bars = 56
    for (i in 0 until bars) {
        val angle = (i.toFloat() / bars) * 2f * PI.toFloat()
        val wave = sin(angle * 3f + phase * 2f * PI.toFloat()).toFloat()
        val shape = when {
            listening -> 0.10f + audio * 0.55f + wave * 0.06f
            thinking || speaking -> 0.18f + 0.16f * (0.5f + 0.5f * wave)
            else -> 0.10f
        }
        val inner = r * 0.58f
        val outer = r * (0.58f + shape.coerceIn(0f, 0.5f))
        val color = lerp(Cyan, Gold, (i.toFloat() / bars + phase) % 1f)
            .copy(alpha = if (activity == "idle") 0.35f else 0.9f)
        drawLine(
            color = color,
            start = Offset(
                center.x + cos(angle) * inner,
                center.y + sin(angle) * inner
            ),
            end = Offset(
                center.x + cos(angle) * outer,
                center.y + sin(angle) * outer
            ),
            strokeWidth = 2.4.dp.toPx()
        )
    }

    // Warm centre.
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Gold.copy(alpha = 0.9f - 0.35f * live),
                Gold.copy(alpha = 0.05f)
            ),
            center = center,
            radius = r * 0.28f
        ),
        radius = r * 0.28f,
        center = center
    )
}
