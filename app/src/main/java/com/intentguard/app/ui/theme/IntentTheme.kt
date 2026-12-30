package com.intentguard.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 严格参照 Apple Human Interface Guidelines (iOS / macOS System Settings & Apple Notes) 官方浅色语义色板。
 */
object IntentColors {
    val Canvas = Color(0xFFF2F2F7)          // systemGroupedBackground
    val Surface = Color(0xFFFFFFFF)         // secondarySystemGroupedBackground
    val SurfaceSubtle = Color(0xFFE5E5EA)   // systemGray5 / segmented track
    val SurfaceField = Color(0xFFEEEEF0)    // tertiarySystemFill / search & text fields
    val SurfaceGlass = Color(0xF5F9F9FB)    // translucent chrome / tab bar
    val Hairline = Color(0xFFD1D1D6)        // opaqueSeparator
    val DividerInset = Color(0xFFE5E5EA)    // separator inside grouped cells

    val InkPrimary = Color(0xFF000000)      // label
    val InkSecondary = Color(0xFF6E6E73)    // secondaryLabel
    val InkTertiary = Color(0xFF8E8E93)     // tertiaryLabel

    val Accent = Color(0xFF007AFF)          // Apple System Blue
    val AccentSoft = Color(0x18007AFF)
    val AccentBlue = Accent
    val AccentBlueSoft = AccentSoft

    val SwitchGreen = Color(0xFF34C759)     // Apple System Green (standard switches)
    val SageGreen = SwitchGreen
    val SageGreenSoft = Color(0x1A34C759)

    val AccentAmber = Color(0xFFFF9500)     // Apple System Orange (Focus mode badge)
    val AccentAmberSoft = Color(0x1AFF9500)

    val MutedRose = Color(0xFFFF3B30)       // Apple System Red (destructive only)
    val MutedRoseSoft = Color(0x18FF3B30)
}

private val AppleLightScheme = lightColorScheme(
    primary = IntentColors.Accent,
    onPrimary = Color.White,
    primaryContainer = IntentColors.AccentSoft,
    onPrimaryContainer = IntentColors.Accent,
    secondary = IntentColors.InkSecondary,
    onSecondary = Color.White,
    background = IntentColors.Canvas,
    onBackground = IntentColors.InkPrimary,
    surface = IntentColors.Surface,
    onSurface = IntentColors.InkPrimary,
    surfaceVariant = IntentColors.SurfaceField,
    onSurfaceVariant = IntentColors.InkSecondary,
    outline = IntentColors.Hairline,
    error = IntentColors.MutedRose
)

val IntentTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 32.sp,
        lineHeight = 38.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.5).sp,
        color = IntentColors.InkPrimary,
        fontFeatureSettings = "tnum"
    ),
    headlineMedium = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp,
        color = IntentColors.InkPrimary,
        fontFeatureSettings = "tnum"
    ),
    titleLarge = TextStyle(
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        color = IntentColors.InkPrimary
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        color = IntentColors.InkPrimary
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
        color = IntentColors.InkPrimary
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
        color = IntentColors.InkSecondary
    ),
    labelMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
        color = IntentColors.InkSecondary
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        color = IntentColors.InkTertiary,
        fontFeatureSettings = "tnum"
    )
)

@Composable
fun IntentGuardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AppleLightScheme,
        typography = IntentTypography,
        content = content
    )
}
