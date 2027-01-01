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
 * Extended DawnUI surface & semantic tokens aligned with WorkBuddy mobile
 * and HuayuOS android-client-v2.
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
    val bgCanvas: Color = surfaceLayer1,
    val bgSurface: Color = cardBg,
    val bgSurfaceSubtle: Color = fieldBg,
    val borderHairline: Color = hairline,
    val textPrimary: Color = if (isDark) Color(0xFFF5F5F5) else Color(0xFF111111),
    val textSecondary: Color = if (isDark) Color(0xFFA0A0A3) else Color(0xFF666666),
    val textMuted: Color = if (isDark) Color(0xFF717175) else Color(0xFF999999),
    val userBubbleBg: Color = if (isDark) Color(0xFF242428) else Color(0xFFECECEA),
    val actionCircleBg: Color = if (isDark) Color(0xFFFFFFFF) else Color(0xFF111111),
    val actionCircleFg: Color = if (isDark) Color(0xFF111111) else Color(0xFFFFFFFF),
    val floatingPillBg: Color = if (isDark) Color(0xFF1C1C1F) else Color(0xFFFFFFFF),
    val subtleDivider: Color = if (isDark) Color(0x12FFFFFF) else Color(0xFFEAEAE8),
    val dangerSoft: Color = errorBg,
)

/**
 * 4pt spacing grid tokens for clean, airy mobile layout rhythm.
 */
object DawnSpacing {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 24.dp
    val screenH: Dp = 16.dp
    val rowMinHeight: Dp = 52.dp
}

object DawnCorners {
    val chip: Dp = 12.dp
    val compactSegment: Dp = 10.dp
    val control: Dp = 14.dp
    val banner: Dp = 16.dp
    val tile: Dp = 18.dp
    val card: Dp = 22.dp
    val groupCard: Dp = 22.dp
    val bubble: Dp = 20.dp
    val dialog: Dp = 26.dp
    val composer: Dp = 26.dp
    val sheet: Dp = 28.dp
    val sheetTop: Dp = 28.dp
    val pill: Dp = 999.dp
}

private val DawnLightExtendedColors = DawnExtendedColors(
    isDark = false,
    accent = Color(0xFF111111),
    accentSoft = Color(0xFFEFEFED),
    success = Color(0xFF15803D),
    successSoft = Color(0xFFEAF5EE),
    warning = Color(0xFFB45309),
    warningSoft = Color(0xFFF8F2E6),
    errorFg = Color(0xFFDC2626),
    errorBg = Color(0xFFFBEFEF),
    errorBorder = Color(0xFFF3D4D4),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFFEFEFED),
    fieldBgFocused = Color(0xFFFFFFFF),
    hairline = Color(0xFFE8E8E6),
    trackBg = Color(0xFFEDEDEB),
    switchTrackOff = Color(0xFFE0E0DE),
    pillSurface = Color(0xFFFFFFFF),
    pillBorderDark = Color(0xFFE8E8E6),
    sheetBg = Color(0xFFF6F6F5),
    cardBg = Color(0xFFFFFFFF),
    surfaceLayer1 = Color(0xFFF6F6F5),
    surfaceLayer2Card = Color(0xFFFFFFFF),
    surfaceLayer3Elevated = Color(0xFFEFEFED),
    overlayScrim = Color(0xCCFFFFFF),
    bgCanvas = Color(0xFFF6F6F5),
    bgSurface = Color(0xFFFFFFFF),
    bgSurfaceSubtle = Color(0xFFEFEFED),
    borderHairline = Color(0xFFE8E8E6),
    textPrimary = Color(0xFF111111),
    textSecondary = Color(0xFF666666),
    textMuted = Color(0xFF999999),
    userBubbleBg = Color(0xFFECECEA),
    actionCircleBg = Color(0xFF111111),
    actionCircleFg = Color(0xFFFFFFFF),
    floatingPillBg = Color(0xFFFFFFFF),
    subtleDivider = Color(0xFFEAEAE8),
    dangerSoft = Color(0xFFFBEFEF),
)

private val DawnDarkExtendedColors = DawnExtendedColors(
    isDark = true,
    accent = Color(0xFFF5F5F5),
    accentSoft = Color(0xFF242428),
    success = Color(0xFF4ADE80),
    successSoft = Color(0xFF15241B),
    warning = Color(0xFFFBBF24),
    warningSoft = Color(0xFF262015),
    errorFg = Color(0xFFFCA5A5),
    errorBg = Color(0xFF2A191B),
    errorBorder = Color(0xFF56282C),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFF222225),
    fieldBgFocused = Color(0xFF28282C),
    hairline = Color(0x14FFFFFF),
    trackBg = Color(0xFF1A1A1D),
    switchTrackOff = Color(0xFF2C2C30),
    pillSurface = Color(0xFF1C1C1F),
    pillBorderDark = Color(0x14FFFFFF),
    sheetBg = Color(0xFF141416),
    cardBg = Color(0xFF18181A),
    surfaceLayer1 = Color(0xFF0E0E0F),
    surfaceLayer2Card = Color(0xFF18181A),
    surfaceLayer3Elevated = Color(0xFF222225),
    overlayScrim = Color(0x73000000),
    bgCanvas = Color(0xFF0E0E0F),
    bgSurface = Color(0xFF18181A),
    bgSurfaceSubtle = Color(0xFF222225),
    borderHairline = Color(0x10FFFFFF),
    textPrimary = Color(0xFFF5F5F5),
    textSecondary = Color(0xFFA0A0A3),
    textMuted = Color(0xFF717175),
    userBubbleBg = Color(0xFF242428),
    actionCircleBg = Color(0xFFFFFFFF),
    actionCircleFg = Color(0xFF111111),
    floatingPillBg = Color(0xFF1C1C1F),
    subtleDivider = Color(0x12FFFFFF),
    dangerSoft = Color(0xFF2A191B),
)

val LocalDawnColors = staticCompositionLocalOf { DawnLightExtendedColors }

val DawnLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF111111),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEFEFED),
    onPrimaryContainer = Color(0xFF111111),
    secondary = Color(0xFF666666),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEFEFED),
    onSecondaryContainer = Color(0xFF111111),
    background = Color(0xFFF6F6F5),
    onBackground = Color(0xFF111111),
    surface = Color(0xFFF6F6F5),
    onSurface = Color(0xFF111111),
    onSurfaceVariant = Color(0xFF666666),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F6F5),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEFEFED),
    surfaceContainerHighest = Color(0xFFE8E8E6),
    outline = Color(0xFFD0D0CE),
    outlineVariant = Color(0xFFE8E8E6),
    error = Color(0xFFDC2626),
    onError = Color.White,
)

val DawnDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFF5F5F5),
    onPrimary = Color(0xFF111111),
    primaryContainer = Color(0xFF222225),
    onPrimaryContainer = Color(0xFFF5F5F5),
    secondary = Color(0xFFA0A0A3),
    onSecondary = Color(0xFF111111),
    secondaryContainer = Color(0xFF222225),
    onSecondaryContainer = Color(0xFFF5F5F5),
    background = Color(0xFF0E0E0F),
    onBackground = Color(0xFFF5F5F5),
    surface = Color(0xFF0E0E0F),
    onSurface = Color(0xFFF5F5F5),
    onSurfaceVariant = Color(0xFFA0A0A3),
    surfaceContainerLowest = Color(0xFF0A0A0B),
    surfaceContainerLow = Color(0xFF141416),
    surfaceContainer = Color(0xFF18181A),
    surfaceContainerHigh = Color(0xFF222225),
    surfaceContainerHighest = Color(0xFF2C2C30),
    outline = Color(0xFF3A3A3F),
    outlineVariant = Color(0x14FFFFFF),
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
    fun dangerSoft(): Color = if (isDark()) DawnDarkExtendedColors.dangerSoft else DawnLightExtendedColors.dangerSoft

    @Composable
    @ReadOnlyComposable
    fun bgCanvas(): Color = if (isDark()) DawnDarkExtendedColors.bgCanvas else DawnLightExtendedColors.bgCanvas

    @Composable
    @ReadOnlyComposable
    fun bgSurface(): Color = if (isDark()) DawnDarkExtendedColors.bgSurface else DawnLightExtendedColors.bgSurface

    @Composable
    @ReadOnlyComposable
    fun bgSurfaceSubtle(): Color =
        if (isDark()) DawnDarkExtendedColors.bgSurfaceSubtle else DawnLightExtendedColors.bgSurfaceSubtle

    @Composable
    @ReadOnlyComposable
    fun borderHairline(): Color =
        if (isDark()) DawnDarkExtendedColors.borderHairline else DawnLightExtendedColors.borderHairline

    @Composable
    @ReadOnlyComposable
    fun textPrimary(): Color =
        if (isDark()) DawnDarkExtendedColors.textPrimary else DawnLightExtendedColors.textPrimary

    @Composable
    @ReadOnlyComposable
    fun textSecondary(): Color =
        if (isDark()) DawnDarkExtendedColors.textSecondary else DawnLightExtendedColors.textSecondary

    @Composable
    @ReadOnlyComposable
    fun textMuted(): Color = if (isDark()) DawnDarkExtendedColors.textMuted else DawnLightExtendedColors.textMuted

    @Composable
    @ReadOnlyComposable
    fun userBubbleBg(): Color =
        if (isDark()) DawnDarkExtendedColors.userBubbleBg else DawnLightExtendedColors.userBubbleBg

    @Composable
    @ReadOnlyComposable
    fun actionCircleBg(): Color =
        if (isDark()) DawnDarkExtendedColors.actionCircleBg else DawnLightExtendedColors.actionCircleBg

    @Composable
    @ReadOnlyComposable
    fun actionCircleFg(): Color =
        if (isDark()) DawnDarkExtendedColors.actionCircleFg else DawnLightExtendedColors.actionCircleFg

    @Composable
    @ReadOnlyComposable
    fun floatingPillBg(): Color =
        if (isDark()) DawnDarkExtendedColors.floatingPillBg else DawnLightExtendedColors.floatingPillBg

    @Composable
    @ReadOnlyComposable
    fun subtleDivider(): Color =
        if (isDark()) DawnDarkExtendedColors.subtleDivider else DawnLightExtendedColors.subtleDivider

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
