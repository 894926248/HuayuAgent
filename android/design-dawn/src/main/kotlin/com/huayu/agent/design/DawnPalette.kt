package com.huayu.agent.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Extended DawnUI surface & semantic tokens aligned 1:1 with HuayuOS android-client-v2.
 */
@Immutable
data class DawnExtendedColors(
    val isDark: Boolean,
    val accent: Color,
    val accentSoft: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val errorFg: Color,
    val errorBg: Color,
    val errorBorder: Color,
    val destructive: Color,
    val fieldBg: Color,
    val fieldBgFocused: Color,
    val hairline: Color,
    val trackBg: Color,
    val switchTrackOff: Color,
    val pillSurface: Color,
    val pillBorderDark: Color,
    val sheetBg: Color,
    val cardBg: Color,
    val surfaceLayer1: Color,
    val surfaceLayer2Card: Color,
    val surfaceLayer3Elevated: Color,
    val overlayScrim: Color,
)

object DawnCorners {
    val chip: Dp = 8.dp
    val compactSegment: Dp = 9.dp
    val control: Dp = 10.dp
    val banner: Dp = 11.dp
    val card: Dp = 16.dp
    val dialog: Dp = 20.dp
    val sheet: Dp = 24.dp
}

private val DawnLightExtendedColors = DawnExtendedColors(
    isDark = false,
    accent = Color(0xFF1677FF),
    accentSoft = Color(0xFFE8F2FF),
    success = Color(0xFF15803D),
    successSoft = Color(0xFFDCFCE7),
    warning = Color(0xFFB45309),
    warningSoft = Color(0xFFFEF3C7),
    errorFg = Color(0xFFDC2626),
    errorBg = Color(0xFFFEF2F2),
    errorBorder = Color(0xFFFECACA),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFFF4F6F9),
    fieldBgFocused = Color(0xFFFFFFFF),
    hairline = Color(0xFFE2E6EE),
    trackBg = Color(0xFFEFF2F6),
    switchTrackOff = Color(0xFFD6DCE5),
    pillSurface = Color(0xFFFFFFFF),
    pillBorderDark = Color(0xFFE2E6EE),
    sheetBg = Color(0xFFF3F5F8),
    cardBg = Color(0xFFFFFFFF),
    surfaceLayer1 = Color(0xFFF4F6FA),
    surfaceLayer2Card = Color(0xFFFFFFFF),
    surfaceLayer3Elevated = Color(0xFFEEF1F7),
    overlayScrim = Color(0xCCFFFFFF),
)

private val DawnDarkExtendedColors = DawnExtendedColors(
    isDark = true,
    accent = Color(0xFF4F8DFF),
    accentSoft = Color(0xFF1A2A44),
    success = Color(0xFF4ADE80),
    successSoft = Color(0xFF112A1C),
    warning = Color(0xFFFBBF24),
    warningSoft = Color(0xFF2D220E),
    errorFg = Color(0xFFFCA5A5),
    errorBg = Color(0xFF2C1619),
    errorBorder = Color(0xFF5C262C),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFF1A1D24),
    fieldBgFocused = Color(0xFF1E222B),
    hairline = Color(0xFF2D323E),
    trackBg = Color(0xFF191C22),
    switchTrackOff = Color(0xFF2B303C),
    pillSurface = Color(0xFF2A3140),
    pillBorderDark = Color(0xFF3A4356),
    sheetBg = Color(0xFF14171F),
    cardBg = Color(0xFF1E222C),
    surfaceLayer1 = Color(0xFF0C0E13),
    surfaceLayer2Card = Color(0xFF161922),
    surfaceLayer3Elevated = Color(0xFF1F2430),
    overlayScrim = Color(0x73000000),
)

val LocalDawnColors = staticCompositionLocalOf { DawnLightExtendedColors }

val DawnLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF1677FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8F2FF),
    onPrimaryContainer = Color(0xFF0F2D66),
    secondary = Color(0xFF4B6BFB),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDF1FA),
    onSecondaryContainer = Color(0xFF1E2B52),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF11141C),
    surface = Color(0xFFF4F6FA),
    onSurface = Color(0xFF11141C),
    onSurfaceVariant = Color(0xFF636B7E),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FC),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEEF1F7),
    surfaceContainerHighest = Color(0xFFE4E9F2),
    outline = Color(0xFFC8D0DF),
    outlineVariant = Color(0xFFE2E6EE),
    error = Color(0xFFDC2626),
    onError = Color.White,
)

val DawnDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF4F8DFF),
    onPrimary = Color(0xFF0A1026),
    primaryContainer = Color(0xFF1A2A44),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFF6C8CFF),
    onSecondary = Color(0xFF0A1026),
    secondaryContainer = Color(0xFF1E2436),
    onSecondaryContainer = Color(0xFFDCE4FF),
    background = Color(0xFF0C0E13),
    onBackground = Color(0xFFF2F4F8),
    surface = Color(0xFF0C0E13),
    onSurface = Color(0xFFF2F4F8),
    onSurfaceVariant = Color(0xFF8E96A8),
    surfaceContainerLowest = Color(0xFF080A0E),
    surfaceContainerLow = Color(0xFF12151D),
    surfaceContainer = Color(0xFF161922),
    surfaceContainerHigh = Color(0xFF1F2430),
    surfaceContainerHighest = Color(0xFF282E3D),
    outline = Color(0xFF333A4D),
    outlineVariant = Color(0xFF2D323E),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF290A0A),
)

/**
 * Authoritative DawnUI color token accessor matching HuayuOS `DawnPalette`.
 */
object DawnPalette {
    @Composable
    @ReadOnlyComposable
    fun current(): DawnExtendedColors =
        if (isDark()) DawnDarkExtendedColors else DawnLightExtendedColors

    @Composable
    @ReadOnlyComposable
    fun isDark(): Boolean = MaterialTheme.colorScheme.background.red < 0.5f

    @Composable
    @ReadOnlyComposable
    fun accent(): Color = if (isDark()) DawnDarkExtendedColors.accent else DawnLightExtendedColors.accent

    @Composable
    @ReadOnlyComposable
    fun accentSoft(): Color = if (isDark()) DawnDarkExtendedColors.accentSoft else DawnLightExtendedColors.accentSoft

    @Composable
    @ReadOnlyComposable
    fun success(): Color = if (isDark()) DawnDarkExtendedColors.success else DawnLightExtendedColors.success

    @Composable
    @ReadOnlyComposable
    fun successSoft(): Color = if (isDark()) DawnDarkExtendedColors.successSoft else DawnLightExtendedColors.successSoft

    @Composable
    @ReadOnlyComposable
    fun warning(): Color = if (isDark()) DawnDarkExtendedColors.warning else DawnLightExtendedColors.warning

    @Composable
    @ReadOnlyComposable
    fun warningSoft(): Color = if (isDark()) DawnDarkExtendedColors.warningSoft else DawnLightExtendedColors.warningSoft

    @Composable
    @ReadOnlyComposable
    fun fieldBg(): Color = if (isDark()) DawnDarkExtendedColors.fieldBg else DawnLightExtendedColors.fieldBg

    @Composable
    @ReadOnlyComposable
    fun fieldBgFocused(): Color =
        if (isDark()) DawnDarkExtendedColors.fieldBgFocused else DawnLightExtendedColors.fieldBgFocused

    @Composable
    @ReadOnlyComposable
    fun hairline(): Color = if (isDark()) DawnDarkExtendedColors.hairline else DawnLightExtendedColors.hairline

    @Composable
    @ReadOnlyComposable
    fun trackBg(): Color = if (isDark()) DawnDarkExtendedColors.trackBg else DawnLightExtendedColors.trackBg

    @Composable
    @ReadOnlyComposable
    fun switchTrackOff(): Color =
        if (isDark()) DawnDarkExtendedColors.switchTrackOff else DawnLightExtendedColors.switchTrackOff

    @Composable
    @ReadOnlyComposable
    fun pillSurface(): Color =
        if (isDark()) DawnDarkExtendedColors.pillSurface else DawnLightExtendedColors.pillSurface

    @Composable
    @ReadOnlyComposable
    fun pillBorderDark(): Color = DawnDarkExtendedColors.pillBorderDark

    @Composable
    @ReadOnlyComposable
    fun sheetBg(): Color = if (isDark()) DawnDarkExtendedColors.sheetBg else DawnLightExtendedColors.sheetBg

    @Composable
    @ReadOnlyComposable
    fun cardBg(): Color = if (isDark()) DawnDarkExtendedColors.cardBg else DawnLightExtendedColors.cardBg

    @Composable
    @ReadOnlyComposable
    fun errorBg(): Color = if (isDark()) DawnDarkExtendedColors.errorBg else DawnLightExtendedColors.errorBg

    @Composable
    @ReadOnlyComposable
    fun errorBorder(): Color =
        if (isDark()) DawnDarkExtendedColors.errorBorder else DawnLightExtendedColors.errorBorder

    @Composable
    @ReadOnlyComposable
    fun errorFg(): Color = if (isDark()) DawnDarkExtendedColors.errorFg else DawnLightExtendedColors.errorFg

    @Composable
    @ReadOnlyComposable
    fun destructive(): Color =
        if (isDark()) DawnDarkExtendedColors.destructive else DawnLightExtendedColors.destructive
}

/**
 * Wraps content with HuayuAgent's authoritative DawnUI theme (color scheme, typography, extended tokens).
 */
@Composable
fun DawnTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DawnDarkColorScheme else DawnLightColorScheme
    val extendedColors = if (darkTheme) DawnDarkExtendedColors else DawnLightExtendedColors
    CompositionLocalProvider(LocalDawnColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = DawnTypography,
            content = content,
        )
    }
}
