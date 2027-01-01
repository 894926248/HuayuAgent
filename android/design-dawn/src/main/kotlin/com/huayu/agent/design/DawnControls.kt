package com.huayu.agent.design

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * In-place button state machine matching authoritative DawnUI interaction semantics:
 * Idle -> Loading -> Success | Error, morphing cleanly inside the button bounds without layout jump.
 */
@Immutable
sealed interface DawnButtonState {
    data object Idle : DawnButtonState
    data class Loading(val label: String? = null) : DawnButtonState
    data class Success(val label: String? = null) : DawnButtonState
    data class Error(val label: String? = null) : DawnButtonState
}

/**
 * DawnUI Sliding-Pill Segmented Control:
 * Smooth animated pill gliding across options with hairline frame and crisp settling curve.
 */
@Composable
fun <T> DawnSegmentedControl(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
    val trackBg = DawnPalette.trackBg()
    val hairline = DawnPalette.hairline()
    val pillBg = DawnPalette.pillSurface()
    val selectedText = DawnPalette.textPrimary()
    val isDark = DawnPalette.isDark()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(RoundedCornerShape(DawnCorners.pill))
            .background(trackBg)
            .padding(3.dp),
    ) {
        val segmentWidth = maxWidth / options.size
        val indicatorOffset by animateDpAsState(
            targetValue = segmentWidth * selectedIndex,
            animationSpec = DawnMotion.segmentSlideSpec(),
            label = "dawn_seg_offset",
        )

        Surface(
            color = pillBg,
            shape = RoundedCornerShape(DawnCorners.pill),
            shadowElevation = if (isDark) 0.dp else 1.5.dp,
            border = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.08f)) else null,
            modifier = Modifier
                .offset(x = indicatorOffset)
                .width(segmentWidth)
                .fillMaxHeight(),
        ) {}

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { idx, option ->
                val isSelected = idx == selectedIndex
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) selectedText else muted,
                    animationSpec = tween(DawnMotion.STATE_MORPH_MS),
                    label = "dawn_seg_txt",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(DawnCorners.pill))
                        .clickable(
                            enabled = enabled,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(option) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labelOf(option),
                        style = DawnTextStyles.controlLabelMedium.copy(
                            fontSize = if (options.size >= 5) 12.sp else 13.5.sp,
                            fontWeight = if (isSelected) {
                                DawnTextStyles.controlLabel.fontWeight
                            } else {
                                DawnTextStyles.controlLabelMedium.fontWeight
                            },
                        ),
                        color = if (enabled) textColor else textColor.copy(alpha = 0.5f),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * DawnUI Tactile Chip Selector Row with 0.94x spring press detent.
 */
@Composable
fun <T> DawnChipRow(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val actionBg = DawnPalette.actionCircleBg()
    val actionFg = DawnPalette.actionCircleFg()
    val fieldBg = DawnPalette.fieldBg()
    val hairline = DawnPalette.hairline()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_CHIP else 1f,
                animationSpec = DawnMotion.pressScaleSpec(),
                label = "dawn_chip_scale",
            )
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) actionBg else fieldBg,
                animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                label = "dawn_chip_bg",
            )
            val borderColor by animateColorAsState(
                targetValue = if (isSelected) Color.Transparent else hairline,
                animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                label = "dawn_chip_border",
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(32.dp)
                    .scale(scale)
                    .clip(RoundedCornerShape(DawnCorners.pill))
                    .background(bgColor)
                    .clickable(
                        enabled = enabled,
                        role = Role.RadioButton,
                        interactionSource = interactionSource,
                        indication = null,
                    ) { onSelect(option) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = labelOf(option),
                    style = DawnTextStyles.compactLabel.copy(
                        fontWeight = if (isSelected) {
                            DawnTextStyles.controlLabel.fontWeight
                        } else {
                            DawnTextStyles.compactLabel.fontWeight
                        },
                    ),
                    color = when {
                        !enabled -> muted.copy(alpha = 0.45f)
                        isSelected -> actionFg
                        else -> muted
                    },
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * DawnUI Tactile Input Field (`.fld` / `.fld.f`):
 * Crisp hairline border, accent focus ring, built-in clear action, and password eye toggle.
 */
@Composable
fun DawnTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    supportingText: String? = null,
    enabled: Boolean = true,
    isPassword: Boolean = false,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    var passwordVisible by remember { mutableStateOf(false) }

    val accent = DawnPalette.accent()
    val errorFg = DawnPalette.errorFg()
    val hairline = DawnPalette.hairline()
    val bgColor by animateColorAsState(
        targetValue = if (focused) DawnPalette.fieldBgFocused() else DawnPalette.fieldBg(),
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "dawn_field_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isError -> errorFg.copy(alpha = 0.75f)
            focused -> accent
            else -> hairline
        },
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "dawn_field_border",
    )
    val borderWidth: Dp = if (focused || isError) 1.25.dp else 0.75.dp
    val textColor = MaterialTheme.colorScheme.onSurface
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    val clearDesc = stringResource(R.string.dawn_action_clear)
    val showPwdDesc = stringResource(R.string.dawn_password_show)
    val hidePwdDesc = stringResource(R.string.dawn_password_hide)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label,
            style = DawnTextStyles.fieldLabel,
            color = if (isError) errorFg else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(DawnCorners.control))
                .background(bgColor)
                .border(
                    width = if (focused || isError) 1.dp else 0.dp,
                    color = if (focused || isError) borderColor else Color.Transparent,
                    shape = RoundedCornerShape(DawnCorners.control),
                )
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            style = DawnTextStyles.body,
                            color = hintColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        enabled = enabled,
                        singleLine = true,
                        interactionSource = interactionSource,
                        keyboardOptions = keyboardOptions,
                        keyboardActions = keyboardActions,
                        visualTransformation = if (isPassword && !passwordVisible) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        textStyle = DawnTextStyles.fieldText.copy(
                            color = if (enabled) textColor else textColor.copy(alpha = 0.55f),
                        ),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (isPassword && value.isNotEmpty() && enabled) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { passwordVisible = !passwordVisible },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = if (passwordVisible) hidePwdDesc else showPwdDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                } else if (!isPassword && value.isNotEmpty() && focused && enabled) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { onValueChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = clearDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
        if (!supportingText.isNullOrBlank()) {
            Text(
                text = supportingText,
                style = DawnTextStyles.caption,
                color = if (isError) errorFg else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * DawnUI Stateful Primary Action Button:
 * Tactile 0.95x press detent with in-place animated morphing across Idle / Loading / Success / Error.
 */
@Composable
fun DawnActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    state: DawnButtonState = DawnButtonState.Idle,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val isBusy = state is DawnButtonState.Loading
    val active = enabled && !isBusy

    val scale by animateFloatAsState(
        targetValue = if (pressed && active) DawnMotion.PRESS_SCALE_PRIMARY else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_btn_scale",
    )

    val isDark = DawnPalette.isDark()
    val primaryBg = DawnPalette.actionCircleBg()
    val primaryFg = DawnPalette.actionCircleFg()
    val successColor = DawnPalette.success()
    val errorColor = DawnPalette.destructive()
    val targetBg = when (state) {
        is DawnButtonState.Loading -> primaryBg.copy(alpha = 0.85f)
        is DawnButtonState.Success -> successColor
        is DawnButtonState.Error -> errorColor
        DawnButtonState.Idle -> if (enabled) primaryBg else primaryBg.copy(alpha = 0.35f)
    }
    val fgColor = when (state) {
        is DawnButtonState.Success -> if (isDark) Color(0xFF0A1F12) else Color.White
        is DawnButtonState.Error -> Color.White
        is DawnButtonState.Loading, DawnButtonState.Idle -> primaryFg
    }
    val bgColor by animateColorAsState(
        targetValue = targetBg,
        animationSpec = tween(DawnMotion.STATE_MORPH_MS),
        label = "dawn_btn_bg",
    )

    val defaultLoadingText = stringResource(R.string.dawn_action_loading)
    val defaultSuccessText = stringResource(R.string.dawn_action_success)
    val defaultErrorText = stringResource(R.string.dawn_action_error)

    Box(
        modifier = modifier
            .height(40.dp)
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.pill))
            .background(bgColor)
            .clickable(
                enabled = active,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = state,
            transitionSpec = {
                fadeIn(tween(DawnMotion.COLOR_TRANSITION_MS)) togetherWith
                    fadeOut(tween(DawnMotion.EXIT_FADE_MS))
            },
            label = "dawn_btn_state",
        ) { current ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                when (current) {
                    is DawnButtonState.Loading -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = fgColor,
                        )
                        Text(
                            text = current.label ?: defaultLoadingText,
                            style = DawnTextStyles.controlLabel,
                            color = fgColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    is DawnButtonState.Success -> {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = null,
                            tint = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = current.label ?: defaultSuccessText,
                            style = DawnTextStyles.controlLabel,
                            color = fgColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    is DawnButtonState.Error -> {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = current.label ?: defaultErrorText,
                            style = DawnTextStyles.controlLabel,
                            color = fgColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    DawnButtonState.Idle -> {
                        if (icon != null) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = fgColor,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Text(
                            text = text,
                            style = DawnTextStyles.controlLabel,
                            color = fgColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Convenience boolean-loading overload mirroring HuayuOS `DawnActionButton` call sites.
 */
@Composable
fun DawnActionButton(
    text: String,
    onClick: () -> Unit,
    loading: Boolean,
    modifier: Modifier = Modifier,
    loadingText: String? = null,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    DawnActionButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        state = if (loading) DawnButtonState.Loading(loadingText) else DawnButtonState.Idle,
        enabled = enabled,
        icon = icon,
    )
}

/**
 * DawnUI Secondary Ghost Button with hairline border, 0.96x press detent, and in-place loading morph.
 */
@Composable
fun DawnGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    loading: Boolean = false,
    loadingText: String = text,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = enabled && !loading
    val scale by animateFloatAsState(
        targetValue = if (pressed && active) DawnMotion.PRESS_SCALE_GHOST else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_ghost_scale",
    )
    val bgColor by animateColorAsState(
        targetValue = if (pressed && active) DawnPalette.trackBg() else Color.Transparent,
        animationSpec = tween(DawnMotion.PRESS_MS),
        label = "dawn_ghost_bg",
    )
    val fgColor = MaterialTheme.colorScheme.onSurface.copy(
        alpha = if (enabled || loading) 0.88f else 0.4f,
    )

    Box(
        modifier = modifier
            .height(40.dp)
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.pill))
            .background(bgColor)
            .border(0.5.dp, DawnPalette.hairline(), RoundedCornerShape(DawnCorners.pill))
            .clickable(
                enabled = active,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = loading,
            transitionSpec = {
                fadeIn(tween(DawnMotion.COLOR_TRANSITION_MS)) togetherWith
                    fadeOut(tween(DawnMotion.EXIT_FADE_MS))
            },
            label = "dawn_ghost_state",
        ) { isBusy ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = DawnPalette.textSecondary(),
                    )
                    Text(
                        text = loadingText,
                        style = DawnTextStyles.controlLabelMedium,
                        color = fgColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = fgColor,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Text(
                        text = text,
                        style = DawnTextStyles.controlLabelMedium,
                        color = fgColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * DawnUI Spring Pill Switch Row (compact 44x26dp track with overshoot thumb travel).
 */
@Composable
fun DawnSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    val activeTrack = DawnPalette.actionCircleBg()
    val activeThumb = DawnPalette.actionCircleFg()
    val trackColor by animateColorAsState(
        targetValue = if (checked) activeTrack else DawnPalette.switchTrackOff(),
        animationSpec = tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut),
        label = "dawn_sw_track",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) activeThumb else Color.White,
        animationSpec = tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut),
        label = "dawn_sw_thumb_color",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 20.dp else 2.dp,
        animationSpec = DawnMotion.switchThumbSpec(),
        label = "dawn_sw_thumb",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = DawnPalette.textSecondary().copy(alpha = if (enabled) 1f else 0.5f),
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = DawnTextStyles.rowTitle,
                color = DawnPalette.textPrimary().copy(alpha = if (enabled) 1f else 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = DawnTextStyles.captionText,
                    color = DawnPalette.textSecondary(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 26.dp)
                .clip(CircleShape)
                .background(trackColor.copy(alpha = if (enabled) 1f else 0.5f)),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(22.dp)
                    .shadow(
                        elevation = if (DawnPalette.isDark()) 0.dp else 1.5.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.08f),
                        spotColor = Color.Black.copy(alpha = 0.12f),
                    )
                    .clip(CircleShape)
                    .background(thumbColor),
            )
        }
    }
}

/**
 * DawnUI Inline Error Banner with gentle horizontal micro-shake on new error message.
 * Accepts concise, user-safe guidance (never raw stack traces or secret values).
 */
@Composable
fun DawnInlineErrorBanner(
    message: String?,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(message) {
        if (!message.isNullOrBlank()) {
            shakeOffset.snapTo(0f)
            for (target in listOf(-8f, 8f, -5f, 5f, -2f, 0f)) {
                shakeOffset.animateTo(target, animationSpec = tween(DawnMotion.SHAKE_STEP_MS))
            }
        }
    }

    val errorIconDesc = stringResource(R.string.dawn_error_icon_desc)
    val dismissDesc = stringResource(R.string.dawn_action_dismiss)
    val retryLabel = actionLabel ?: stringResource(R.string.dawn_action_retry)

    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = expandVertically(tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut)) +
            fadeIn(tween(DawnMotion.STATE_MORPH_MS)),
        exit = shrinkVertically(tween(DawnMotion.BANNER_EXIT_MS)) +
            fadeOut(tween(DawnMotion.EXIT_FADE_MS)),
        modifier = modifier,
    ) {
        val text = message.orEmpty()
        val errorFg = DawnPalette.errorFg()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(shakeOffset.value.roundToInt(), 0) }
                .clip(RoundedCornerShape(DawnCorners.banner))
                .background(DawnPalette.errorBg())
                .border(0.5.dp, DawnPalette.errorBorder(), RoundedCornerShape(DawnCorners.banner))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = errorIconDesc,
                tint = errorFg,
                modifier = Modifier.size(17.dp),
            )
            Text(
                text = text,
                style = DawnTextStyles.inlineBanner,
                color = errorFg,
                modifier = Modifier.weight(1f),
            )
            if (onAction != null) {
                Text(
                    text = retryLabel,
                    style = DawnTextStyles.compactLabel.copy(
                        fontWeight = DawnTextStyles.controlLabel.fontWeight,
                    ),
                    color = errorFg,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(DawnCorners.chip))
                        .clickable(role = Role.Button, onClick = onAction)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
            if (onDismiss != null) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .semantics { contentDescription = dismissDesc }
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = null,
                        tint = errorFg.copy(alpha = 0.8f),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

/**
 * Soft rounded icon badge used across dialogs, option rows, and status headers.
 */
@Composable
fun DawnIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = DawnPalette.textSecondary(),
    containerColor: Color = Color.Transparent,
    iconSize: Dp = 20.dp,
    cornerRadius: Dp = DawnCorners.pill,
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(RoundedCornerShape(cornerRadius))
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}
