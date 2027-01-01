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
    val textPrimary: Color = if (isDark) Color(0xFFF2F4F8) else Color(0xFF11141C),
    val textSecondary: Color = if (isDark) Color(0xFF949CB0) else Color(0xFF61697B),
    val textMuted: Color = if (isDark) Color(0xFF6D768A) else Color(0xFF8E96A8),
    val userBubbleBg: Color = if (isDark) Color(0xFF222733) else Color(0xFFEEF0F4),
    val actionCircleBg: Color = if (isDark) Color(0xFFF2F4F8) else Color(0xFF14171F),
    val actionCircleFg: Color = if (isDark) Color(0xFF11141C) else Color(0xFFFFFFFF),
    val floatingPillBg: Color = if (isDark) Color(0xFF1D222E) else Color(0xFFFFFFFF),
    val subtleDivider: Color = if (isDark) Color(0xFF232938) else Color(0xFFE8EBF0),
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
    val chip: Dp = 8.dp
    val compactSegment: Dp = 9.dp
    val control: Dp = 10.dp
    val banner: Dp = 11.dp
    val tile: Dp = 14.dp
    val card: Dp = 16.dp
    val groupCard: Dp = 16.dp
    val bubble: Dp = 16.dp
    val dialog: Dp = 20.dp
    val composer: Dp = 24.dp
    val sheet: Dp = 24.dp
    val sheetTop: Dp = 24.dp
    val pill: Dp = 999.dp
}

private val DawnLightExtendedColors = DawnExtendedColors(
    isDark = false,
    accent = Color(0xFF1677FF),
    accentSoft = Color(0xFFEBF3FF),
    success = Color(0xFF15803D),
    successSoft = Color(0xFFE7F6EC),
    warning = Color(0xFFB45309),
    warningSoft = Color(0xFFFDF4E3),
    errorFg = Color(0xFFDC2626),
    errorBg = Color(0xFFFDEEEE),
    errorBorder = Color(0xFFF8D0D0),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFFF1F3F6),
    fieldBgFocused = Color(0xFFFFFFFF),
    hairline = Color(0xFFE7EAEF),
    trackBg = Color(0xFFEEF0F4),
    switchTrackOff = Color(0xFFD6DCE5),
    pillSurface = Color(0xFFFFFFFF),
    pillBorderDark = Color(0xFFE7EAEF),
    sheetBg = Color(0xFFF7F8FA),
    cardBg = Color(0xFFFFFFFF),
    surfaceLayer1 = Color(0xFFF7F8FA),
    surfaceLayer2Card = Color(0xFFFFFFFF),
    surfaceLayer3Elevated = Color(0xFFF1F3F6),
    overlayScrim = Color(0xCCFFFFFF),
    bgCanvas = Color(0xFFF7F8FA),
    bgSurface = Color(0xFFFFFFFF),
    bgSurfaceSubtle = Color(0xFFF1F3F6),
    borderHairline = Color(0xFFE7EAEF),
    textPrimary = Color(0xFF11141C),
    textSecondary = Color(0xFF61697B),
    textMuted = Color(0xFF8E96A8),
    userBubbleBg = Color(0xFFEEF0F4),
    actionCircleBg = Color(0xFF14171F),
    actionCircleFg = Color(0xFFFFFFFF),
    floatingPillBg = Color(0xFFFFFFFF),
    subtleDivider = Color(0xFFE8EBF0),
    dangerSoft = Color(0xFFFDEEEE),
)

private val DawnDarkExtendedColors = DawnExtendedColors(
    isDark = true,
    accent = Color(0xFF4F8DFF),
    accentSoft = Color(0xFF1A2A44),
    success = Color(0xFF4ADE80),
    successSoft = Color(0xFF13261C),
    warning = Color(0xFFFBBF24),
    warningSoft = Color(0xFF2A2112),
    errorFg = Color(0xFFFCA5A5),
    errorBg = Color(0xFF2B181B),
    errorBorder = Color(0xFF5C262C),
    destructive = Color(0xFFDC2626),
    fieldBg = Color(0xFF1D222E),
    fieldBgFocused = Color(0xFF222733),
    hairline = Color(0xFF252B38),
    trackBg = Color(0xFF191D26),
    switchTrackOff = Color(0xFF2B303C),
    pillSurface = Color(0xFF1D222E),
    pillBorderDark = Color(0xFF2C3445),
    sheetBg = Color(0xFF12151D),
    cardBg = Color(0xFF161922),
    surfaceLayer1 = Color(0xFF0C0E13),
    surfaceLayer2Card = Color(0xFF161922),
    surfaceLayer3Elevated = Color(0xFF1F2430),
    overlayScrim = Color(0x73000000),
    bgCanvas = Color(0xFF0C0E13),
    bgSurface = Color(0xFF161922),
    bgSurfaceSubtle = Color(0xFF1D222E),
    borderHairline = Color(0xFF252B38),
    textPrimary = Color(0xFFF2F4F8),
    textSecondary = Color(0xFF949CB0),
    textMuted = Color(0xFF6D768A),
    userBubbleBg = Color(0xFF222733),
    actionCircleBg = Color(0xFFF2F4F8),
    actionCircleFg = Color(0xFF11141C),
    floatingPillBg = Color(0xFF1D222E),
    subtleDivider = Color(0xFF232938),
    dangerSoft = Color(0xFF2B181B),
)

val LocalDawnColors = staticCompositionLocalOf { DawnLightExtendedColors }

val DawnLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF14171F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF1F3F6),
    onPrimaryContainer = Color(0xFF11141C),
    secondary = Color(0xFF61697B),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF1F3F6),
    onSecondaryContainer = Color(0xFF11141C),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF11141C),
    surface = Color(0xFFF7F8FA),
    onSurface = Color(0xFF11141C),
    onSurfaceVariant = Color(0xFF61697B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F8FA),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF1F3F6),
    surfaceContainerHighest = Color(0xFFE7EAEF),
    outline = Color(0xFFC8D0DF),
    outlineVariant = Color(0xFFE7EAEF),
    error = Color(0xFFDC2626),
    onError = Color.White,
)

val DawnDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFF2F4F8),
    onPrimary = Color(0xFF11141C),
    primaryContainer = Color(0xFF1D222E),
    onPrimaryContainer = Color(0xFFF2F4F8),
    secondary = Color(0xFF949CB0),
    onSecondary = Color(0xFF11141C),
    secondaryContainer = Color(0xFF1D222E),
    onSecondaryContainer = Color(0xFFF2F4F8),
    background = Color(0xFF0C0E13),
    onBackground = Color(0xFFF2F4F8),
    surface = Color(0xFF0C0E13),
    onSurface = Color(0xFFF2F4F8),
    onSurfaceVariant = Color(0xFF949CB0),
    surfaceContainerLowest = Color(0xFF080A0E),
    surfaceContainerLow = Color(0xFF12151D),
    surfaceContainer = Color(0xFF161922),
    surfaceContainerHigh = Color(0xFF1F2430),
    surfaceContainerHighest = Color(0xFF282E3D),
    outline = Color(0xFF333A4D),
    outlineVariant = Color(0xFF252B38),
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
