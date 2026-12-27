package dev.drift.torrent.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.drift.torrent.data.prefs.ThemeMode

@Immutable
data class DriftSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val warning: Color
)

private val DarkSemanticColors = DriftSemanticColors(
    success = Color(0xFF4ADE80),
    onSuccess = Color(0xFF052E16),
    warning = Color(0xFFFFB74D)
)

private val LightSemanticColors = DriftSemanticColors(
    success = Color(0xFF15803D),
    onSuccess = Color.White,
    warning = Color(0xFF9B5A00)
)

val LocalDriftSemanticColors = staticCompositionLocalOf { DarkSemanticColors }

private val DriftDarkScheme = darkColorScheme(
    primary = Color(0xFF4FD1C5),
    onPrimary = Color(0xFF003734),
    primaryContainer = Color(0xFF004F4B),
    onPrimaryContainer = Color(0xFF8FF5EB),
    secondary = Color(0xFF91C7F4),
    onSecondary = Color(0xFF003352),
    secondaryContainer = Color(0xFF004A75),
    onSecondaryContainer = Color(0xFFCDE5FF),
    tertiary = Color(0xFFFFB74D),
    onTertiary = Color(0xFF4A2800),
    tertiaryContainer = Color(0xFF6B3B00),
    onTertiaryContainer = Color(0xFFFFDDB2),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE6ECF4),
    surface = Color(0xFF0B0F14),
    onSurface = Color(0xFFE6ECF4),
    surfaceVariant = Color(0xFF1F2A37),
    onSurfaceVariant = Color(0xFFA7B5C6),
    surfaceContainerLowest = Color(0xFF070A0E),
    surfaceContainerLow = Color(0xFF10151C),
    surfaceContainer = Color(0xFF141B24),
    surfaceContainerHigh = Color(0xFF1B2430),
    surfaceContainerHighest = Color(0xFF232E3C),
    outline = Color(0xFF4B596A),
    outlineVariant = Color(0xFF25303E),
    error = Color(0xFFFF8A80),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF7A1D18),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val DriftLightScheme = lightColorScheme(
    primary = Color(0xFF006A64),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF9EF2EB),
    onPrimaryContainer = Color(0xFF00201E),
    secondary = Color(0xFF20618D),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1E4FF),
    onSecondaryContainer = Color(0xFF001D35),
    tertiary = Color(0xFF9B5A00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDDB2),
    onTertiaryContainer = Color(0xFF331B00),
    background = Color(0xFFF5F8FA),
    onBackground = Color(0xFF121820),
    surface = Color(0xFFF5F8FA),
    onSurface = Color(0xFF121820),
    surfaceVariant = Color(0xFFDFE7EE),
    onSurfaceVariant = Color(0xFF43505E),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEEF3F7),
    surfaceContainer = Color(0xFFE6EDF2),
    surfaceContainerHigh = Color(0xFFDCE5EC),
    surfaceContainerHighest = Color(0xFFD2DDE6),
    outline = Color(0xFF677584),
    outlineVariant = Color(0xFFC2CFD9),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val DriftShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

private val DriftTypography = Typography(
    displaySmall = TextStyle(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp, fontFeatureSettings = "tnum"),
    headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum"),
    labelLarge = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
    labelSmall = TextStyle(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
)

private fun ColorScheme.asAmoledBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF07090C),
    surfaceContainer = Color(0xFF0C0F14),
    surfaceContainerHigh = Color(0xFF14181F),
    surfaceContainerHighest = Color(0xFF1B2029)
)

@Composable
fun DriftTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    amoledBlack: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val baseScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DriftDarkScheme
        else -> DriftLightScheme
    }
    val finalScheme = if (darkTheme && amoledBlack) baseScheme.asAmoledBlack() else baseScheme
    val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors

    CompositionLocalProvider(LocalDriftSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = finalScheme,
            shapes = DriftShapes,
            typography = DriftTypography,
            content = content
        )
    }
}
