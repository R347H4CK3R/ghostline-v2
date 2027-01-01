package dev.dell.rsv

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val GhostlineColors = darkColorScheme(
    primary = Color(0xFFFF334F),
    onPrimary = Color(0xFF160007),
    primaryContainer = Color(0xFF4D1420),
    onPrimaryContainer = Color(0xFFFFD9DE),
    secondary = Color(0xFFFFB3BE),
    onSecondary = Color(0xFF351017),
    secondaryContainer = Color(0xFF3E202A),
    onSecondaryContainer = Color(0xFFFFD9DE),
    tertiary = Color(0xFF9EE6B5),
    onTertiary = Color(0xFF06321B),
    background = Color(0xFF0B0C10),
    onBackground = Color(0xFFF7F4F5),
    surface = Color(0xFF14151C),
    onSurface = Color(0xFFF7F4F5),
    surfaceVariant = Color(0xFF252630),
    onSurfaceVariant = Color(0xFFC7C4CD),
    outline = Color(0xFF898592),
    outlineVariant = Color(0xFF42404A),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF4B0007),
    errorContainer = Color(0xFF532025),
    onErrorContainer = Color(0xFFFFDAD6)
)

@Composable
internal fun GhostlineTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = GhostlineColors, content = content)
}
