package com.dzynova.netfusion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.dzynova.netfusion.R

/** Data channels keep their own colours; everything else stays monochrome. */
data class InstrumentLinkColors(
    val wifi: Color,
    val cellular: Color,
    val ethernet: Color,
    val idle: Color,
)

val LocalLinkColors = staticCompositionLocalOf {
    InstrumentLinkColors(
        wifi = Color(0xFF4FD1C5),
        cellular = Color(0xFF7C9EFF),
        ethernet = Color(0xFFFFB020),
        idle = Color(0xFF5E5E66),
    )
}

private val DarkLinkColors = InstrumentLinkColors(
    wifi = Color(0xFF4FD1C5),
    cellular = Color(0xFF7C9EFF),
    ethernet = Color(0xFFFFB020),
    idle = Color(0xFF5E5E66),
)

private val LightLinkColors = InstrumentLinkColors(
    wifi = Color(0xFF0B7A70),
    cellular = Color(0xFF3D5BD9),
    ethernet = Color(0xFF9A5A00),
    idle = Color(0xFFA19C92),
)

private val InstrumentDark = darkColorScheme(
    primary = Color(0xFFE9E9ED),
    onPrimary = Color(0xFF0A0A0B),
    primaryContainer = Color(0xFF1C1C21),
    onPrimaryContainer = Color(0xFFE9E9ED),
    secondary = Color(0xFF4FD1C5),
    onSecondary = Color(0xFF00201C),
    secondaryContainer = Color(0xFF10312E),
    onSecondaryContainer = Color(0xFFB9FFF4),
    tertiary = Color(0xFF7C9EFF),
    onTertiary = Color(0xFF0A1A3C),
    tertiaryContainer = Color(0xFF18264A),
    onTertiaryContainer = Color(0xFFD9E2FF),
    background = Color(0xFF0A0A0B),
    onBackground = Color(0xFFECECEF),
    surface = Color(0xFF141417),
    onSurface = Color(0xFFECECEF),
    surfaceVariant = Color(0xFF1E1E23),
    onSurfaceVariant = Color(0xFFA3A3AD),
    surfaceContainer = Color(0xFF17171B),
    surfaceContainerHigh = Color(0xFF1D1D22),
    outline = Color(0xFF45454E),
    outlineVariant = Color(0xFF2E2E35),
    error = Color(0xFFFF6B7A),
    onError = Color(0xFF2A0008),
    errorContainer = Color(0xFF3A0D14),
    onErrorContainer = Color(0xFFFFD9DE),
)

private val InstrumentLight = lightColorScheme(
    primary = Color(0xFF16161A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6E6E0),
    onPrimaryContainer = Color(0xFF16161A),
    secondary = Color(0xFF0B7A70),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCF3EE),
    onSecondaryContainer = Color(0xFF00201C),
    tertiary = Color(0xFF3D5BD9),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFDDE3FF),
    onTertiaryContainer = Color(0xFF0A1A3C),
    background = Color(0xFFF3F3F0),
    onBackground = Color(0xFF16161A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF16161A),
    surfaceVariant = Color(0xFFE6E6E0),
    onSurfaceVariant = Color(0xFF4E4E57),
    surfaceContainer = Color(0xFFF0F0EC),
    surfaceContainerHigh = Color(0xFFE8E8E3),
    outline = Color(0xFF9E9E96),
    outlineVariant = Color(0xFFC9C9C0),
    error = Color(0xFFB3263E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBE4E7),
    onErrorContainer = Color(0xFF5C1022),
)

val InstrumentSans = FontFamily(
    Font(R.font.ibm_plex_sans_regular, FontWeight.Normal),
    Font(R.font.ibm_plex_sans_medium, FontWeight.Medium),
    Font(R.font.ibm_plex_sans_semibold, FontWeight.SemiBold),
)

val InstrumentMono = FontFamily(
    Font(R.font.ibm_plex_mono_regular, FontWeight.Normal),
    Font(R.font.ibm_plex_mono_medium, FontWeight.Medium),
)

private val InstrumentType = Typography(
    displayLarge = TextStyle(
        fontFamily = InstrumentMono,
        fontWeight = FontWeight.Medium,
        fontSize = 78.sp,
        lineHeight = 74.sp,
        letterSpacing = (-2.6).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = InstrumentMono,
        fontWeight = FontWeight.Medium,
        fontSize = 56.sp,
        lineHeight = 54.sp,
        letterSpacing = (-1.8).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = InstrumentMono,
        fontWeight = FontWeight.Medium,
        fontSize = 42.sp,
        lineHeight = 44.sp,
        letterSpacing = (-1.2).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.6).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Medium,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = InstrumentSans,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = InstrumentMono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.5.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = InstrumentMono,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.8.sp,
    ),
)

private val InstrumentShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun NetFusionTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (dark) InstrumentDark else InstrumentLight,
        typography = InstrumentType,
        shapes = InstrumentShapes,
    ) {
        CompositionLocalProvider(
            LocalLinkColors provides if (dark) DarkLinkColors else LightLinkColors,
            content = content,
        )
    }
}
