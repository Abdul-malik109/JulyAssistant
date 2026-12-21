package com.july.assistant.ui.theme

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext

private val PrimaryContainer = Color(0xFF0F2A20)
private val SecondaryContainer = Color(0xFF12301F)
private val OutlineStrong = Color(0xFF3A3A3C)

private val ObsidianScheme = darkColorScheme(
    primary = Sage,
    onPrimary = Obsidian,
    primaryContainer = PrimaryContainer,
    onPrimaryContainer = SageSoft,
    secondary = SageSoft,
    onSecondary = Obsidian,
    secondaryContainer = SecondaryContainer,
    onSecondaryContainer = TextPrimary,
    tertiary = BronzeGlow,
    onTertiary = TextPrimary,
    background = Obsidian,
    onBackground = TextPrimary,
    surface = ObsidianTint,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianElevated,
    onSurfaceVariant = TextMuted,
    outline = OutlineStrong,
    outlineVariant = Hairline,
    error = Crimson,
    onError = TextPrimary
)

@Composable
fun JulyAssistantTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    // The obsidian palette is intentionally always dark: it is the app identity
    // and keeps OLED power use low on 4 GB devices.
    (context as? Activity)?.window?.let { window ->
        window.statusBarColor = Obsidian.toArgb()
        window.navigationBarColor = Obsidian.toArgb()
    }

    MaterialTheme(
        colorScheme = ObsidianScheme,
        typography = Typography,
        content = content
    )
}
