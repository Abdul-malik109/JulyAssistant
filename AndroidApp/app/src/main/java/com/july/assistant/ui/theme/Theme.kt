package com.july.assistant.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext

private val DarkScheme = darkColorScheme(
    primary = AuroraViolet,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF2A2352),
    onPrimaryContainer = Ink,
    secondary = AuroraMint,
    onSecondary = Color(0xFF00201B),
    secondaryContainer = Color(0xFF0C3B35),
    onSecondaryContainer = Color(0xFFB9FFF3),
    tertiary = AuroraRose,
    onTertiary = Color(0xFF320A1B),
    background = Midnight,
    onBackground = Ink,
    surface = MidnightSurface,
    onSurface = Ink,
    surfaceVariant = MidnightElevated,
    onSurfaceVariant = InkMuted,
    outline = MidnightOutline,
    outlineVariant = Color(0xFF222233),
    error = Color(0xFFFF6B81),
    onError = Color(0xFF2A0008)
)

private val LightScheme = lightColorScheme(
    primary = AuroraVioletDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6E2FF),
    onPrimaryContainer = Color(0xFF211A6B),
    secondary = AuroraMintDeep,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD3FFF7),
    onSecondaryContainer = Color(0xFF00382F),
    tertiary = AuroraRose,
    onTertiary = Color.White,
    background = Dawn,
    onBackground = InkDark,
    surface = DawnSurface,
    onSurface = InkDark,
    surfaceVariant = DawnElevated,
    onSurfaceVariant = InkDarkMuted,
    outline = DawnOutline,
    outlineVariant = Color(0xFFEAE6F7),
    error = Color(0xFFC42B48),
    onError = Color.White
)

@Composable
fun JulyAssistantTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkScheme
        else -> LightScheme
    }
    // Keep the status/navigation bars in step with the app palette.
    (context as? Activity)?.window?.let { window ->
        window.statusBarColor = colorScheme.background.toArgb()
        window.navigationBarColor = colorScheme.background.toArgb()
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
