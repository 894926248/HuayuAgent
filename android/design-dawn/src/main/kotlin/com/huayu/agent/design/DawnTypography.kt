package com.huayu.agent.design

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Restrained DawnUI typographic hierarchy aligned with HuayuOS android-client-v2.
 * Uses crisp SemiBold titles and tight optical tracking without legacy small-caps distortion.
 */
object DawnTextStyles {
    val brandTitle: TextStyle = TextStyle(
        fontSize = 19.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp,
    )

    val appBarTitle: TextStyle = TextStyle(
        fontSize = 19.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.15).sp,
    )

    val sectionTitle: TextStyle = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    )

    val dialogTitle: TextStyle = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
    )

    val controlLabel: TextStyle = TextStyle(
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
    )

    val controlLabelMedium: TextStyle = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    )

    val compactLabel: TextStyle = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    )

    val fieldLabel: TextStyle = TextStyle(
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
    )

    val fieldText: TextStyle = TextStyle(
        fontSize = 14.5.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    )

    val body: TextStyle = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    )

    val inlineBanner: TextStyle = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Medium,
    )

    val caption: TextStyle = TextStyle(
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Normal,
    )

    val mono: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
    )
}

val DawnTypography: Typography = Typography(
    titleLarge = DawnTextStyles.sectionTitle,
    titleMedium = DawnTextStyles.dialogTitle,
    bodyMedium = DawnTextStyles.body,
    bodySmall = DawnTextStyles.caption,
    labelLarge = DawnTextStyles.controlLabel,
    labelMedium = DawnTextStyles.compactLabel,
    labelSmall = DawnTextStyles.fieldLabel,
)
