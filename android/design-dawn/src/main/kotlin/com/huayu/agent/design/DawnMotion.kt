package com.huayu.agent.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.Dp

/**
 * Authoritative DawnUI motion curves & timing tokens (https://dawnui.csuyincs.dpdns.org/).
 * Faithfully matches HuayuOS `DawnControls.kt` spring overshoot curves and crisp settling timings.
 */
object DawnMotion {
    /** DawnUI `--spring` / `--over`: cubic-bezier(.34, 1.56, .64, 1) */
    val SpringOvershoot = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1.0f)

    /** DawnUI `--out`: cubic-bezier(.2, .8, .2, 1) */
    val CrispOut = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1.0f)

    /** DawnUI `--io`: cubic-bezier(.6, 0, .2, 1) */
    val SlideEase = CubicBezierEasing(0.6f, 0.0f, 0.2f, 1.0f)

    const val PRESS_MS: Int = 110
    const val COLOR_TRANSITION_MS: Int = 150
    const val STATE_MORPH_MS: Int = 160
    const val EXIT_FADE_MS: Int = 120
    const val SEGMENT_SLIDE_MS: Int = 220
    const val SWITCH_SLIDE_MS: Int = 220
    const val BANNER_ENTER_MS: Int = 180
    const val BANNER_EXIT_MS: Int = 140
    const val SHAKE_STEP_MS: Int = 38

    const val PRESS_SCALE_PRIMARY: Float = 0.95f
    const val PRESS_SCALE_CHIP: Float = 0.94f
    const val PRESS_SCALE_GHOST: Float = 0.96f

    fun pressScaleSpec() = tween<Float>(
        durationMillis = PRESS_MS,
        easing = SpringOvershoot,
    )

    fun segmentSlideSpec() = tween<Dp>(
        durationMillis = SEGMENT_SLIDE_MS,
        easing = CrispOut,
    )

    fun switchThumbSpec() = tween<Dp>(
        durationMillis = SWITCH_SLIDE_MS,
        easing = SpringOvershoot,
    )

    fun springDetentFloatSpec() = spring<Float>(
        dampingRatio = 0.58f,
        stiffness = Spring.StiffnessMediumLow,
    )
}
