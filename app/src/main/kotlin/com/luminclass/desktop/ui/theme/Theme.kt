package com.luminclass.desktop.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F5C8B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFCFE4F5),
    onPrimaryContainer = Color(0xFF0A2B44),
    secondary = Color(0xFF52606B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD6E4EF),
    onSecondaryContainer = Color(0xFF101C25),
    tertiary = Color(0xFF7A5F16),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5E1A6),
    onTertiaryContainer = Color(0xFF261A00),
    background = Color(0xFFF7FAFC),
    onBackground = Color(0xFF191C1E),
    surface = Color(0xFFFBFCFE),
    onSurface = Color(0xFF191C1E),
    surfaceVariant = Color(0xFFE1E6EB),
    onSurfaceVariant = Color(0xFF42484D),
    outline = Color(0xFF74848F),
    outlineVariant = Color(0xFFC3CBD2)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9CCBF5),
    onPrimary = Color(0xFF00344F),
    primaryContainer = Color(0xFF1B4A6B),
    onPrimaryContainer = Color(0xFFCFE4F5),
    secondary = Color(0xFFB9C8D4),
    onSecondary = Color(0xFF24313B),
    secondaryContainer = Color(0xFF3A4752),
    onSecondaryContainer = Color(0xFFD6E4EF),
    tertiary = Color(0xFFE0C579),
    onTertiary = Color(0xFF3F2E00),
    tertiaryContainer = Color(0xFF5A4600),
    onTertiaryContainer = Color(0xFFF5E1A6),
    background = Color(0xFF0D1113),
    onBackground = Color(0xFFE1E2E5),
    surface = Color(0xFF111416),
    onSurface = Color(0xFFE1E2E5),
    surfaceVariant = Color(0xFF42484D),
    onSurfaceVariant = Color(0xFFC1C7CC),
    outline = Color(0xFF8B9297),
    outlineVariant = Color(0xFF42484D)
)

private val LuminClassShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun LuminClassTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        shapes = LuminClassShapes,
        typography = Typography(),
        content = content
    )
}
