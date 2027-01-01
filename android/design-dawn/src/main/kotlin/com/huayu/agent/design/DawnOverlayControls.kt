package com.huayu.agent.design

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties

/**
 * DawnUI Destructive Action Button with tactile press detent and in-place loading morph.
 */
@Composable
fun DawnDestructiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    loadingText: String? = null,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = enabled && !loading
    val scale by animateFloatAsState(
        targetValue = if (pressed && active) DawnMotion.PRESS_SCALE_PRIMARY else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_destructive_btn_scale",
    )
    val baseRed = DawnPalette.destructive()
    val bgColor by animateColorAsState(
        targetValue = when {
            loading -> baseRed.copy(alpha = 0.85f)
            enabled -> baseRed
            else -> baseRed.copy(alpha = 0.35f)
        },
        animationSpec = tween(DawnMotion.STATE_MORPH_MS),
        label = "dawn_destructive_btn_bg",
    )
    val resolvedLoadingText = loadingText ?: stringResource(R.string.dawn_action_loading)

    Box(
        modifier = modifier
            .height(36.dp)
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.control))
            .background(bgColor)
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
            label = "dawn_destructive_btn_state",
        ) { isBusy ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Text(
                        text = resolvedLoadingText,
                        style = DawnTextStyles.controlLabel,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Text(
                        text = text,
                        style = DawnTextStyles.controlLabel,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * Compact circular close button used inside DawnUI sheets and overlay headers.
 */
@Composable
fun DawnSheetCloseButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val closeDesc = stringResource(R.string.dawn_action_close)
    Box(
        modifier = modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(DawnPalette.trackBg())
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = closeDesc,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * Unified DawnUI Modal Dialog replacing raw Material3 AlertDialog across HuayuAgent.
 */
@Composable
fun DawnDialog(
    onDismissRequest: () -> Unit,
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String? = null,
    showDismissButton: Boolean = true,
    onDismissAction: (() -> Unit)? = onDismissRequest,
    confirmEnabled: Boolean = true,
    confirmLoading: Boolean = false,
    confirmLoadingText: String? = null,
    destructive: Boolean = false,
    errorMessage: String? = null,
    icon: ImageVector? = null,
    properties: DialogProperties = DialogProperties(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val cardBg = DawnPalette.cardBg()
    val hairline = DawnPalette.hairline()
    val badgeTint = if (destructive) DawnPalette.errorFg() else DawnPalette.accent()
    val resolvedDismissLabel = dismissLabel ?: stringResource(R.string.dawn_action_cancel)

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        Surface(
            shape = RoundedCornerShape(DawnCorners.dialog),
            color = cardBg,
            border = BorderStroke(0.75.dp, hairline),
            shadowElevation = 8.dp,
            tonalElevation = 0.dp,
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (icon != null) {
                        DawnIconBadge(
                            icon = icon,
                            tint = badgeTint,
                            containerColor = if (destructive) DawnPalette.errorBg() else DawnPalette.accentSoft(),
                        )
                    }
                    Text(
                        text = title,
                        style = DawnTextStyles.dialogTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )

                DawnInlineErrorBanner(message = errorMessage)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showDismissButton && onDismissAction != null) {
                        DawnGhostButton(
                            text = resolvedDismissLabel,
                            enabled = !confirmLoading,
                            onClick = onDismissAction,
                        )
                    }
                    if (destructive) {
                        DawnDestructiveButton(
                            text = confirmLabel,
                            enabled = confirmEnabled,
                            loading = confirmLoading,
                            loadingText = confirmLoadingText,
                            onClick = onConfirm,
                        )
                    } else {
                        DawnActionButton(
                            text = confirmLabel,
                            loading = confirmLoading,
                            loadingText = confirmLoadingText,
                            enabled = confirmEnabled,
                            onClick = onConfirm,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Unified DawnUI Dropdown Menu with consistent 16.dp corners, card surface, and hairline border.
 */
@Composable
fun DawnDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 4.dp),
    properties: PopupProperties = PopupProperties(focusable = true),
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        offset = offset,
        properties = properties,
        shape = RoundedCornerShape(DawnCorners.card),
        containerColor = DawnPalette.cardBg(),
        tonalElevation = 0.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
        modifier = modifier,
        content = content,
    )
}

@Composable
fun DawnDropdownMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    destructive: Boolean = false,
    trailingText: String? = null,
) {
    val accent = DawnPalette.accent()
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
        destructive -> DawnPalette.errorFg()
        selected -> accent
        else -> MaterialTheme.colorScheme.onSurface
    }
    val iconColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
        destructive -> DawnPalette.errorFg()
        selected -> accent
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    DropdownMenuItem(
        text = {
            Text(
                text = text,
                style = DawnTextStyles.body.copy(
                    fontWeight = if (selected) {
                        DawnTextStyles.controlLabel.fontWeight
                    } else {
                        DawnTextStyles.body.fontWeight
                    },
                ),
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = icon?.let { vector ->
            {
                Icon(
                    imageVector = vector,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
        trailingIcon = trailingText?.takeIf { it.isNotBlank() }?.let { badge ->
            {
                Text(
                    text = badge,
                    style = DawnTextStyles.fieldLabel,
                    color = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        },
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
    )
}

@Composable
fun DawnDropdownDivider(
    modifier: Modifier = Modifier,
) {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = DawnPalette.hairline(),
        modifier = modifier.padding(vertical = 4.dp),
    )
}

/**
 * Unified DawnUI Modal Bottom Sheet container for form/settings/filter sheets.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DawnBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    showCloseButton: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetBg = DawnPalette.sheetBg()
    val hairline = DawnPalette.hairline()

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = DawnCorners.sheet, topEnd = DawnCorners.sheet),
        tonalElevation = 0.dp,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(hairline),
            )
        },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            if (!title.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 14.dp, top = 4.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = title,
                            style = DawnTextStyles.dialogTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = DawnTextStyles.caption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (showCloseButton) {
                        DawnSheetCloseButton(onClick = onDismissRequest)
                    }
                }
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = hairline,
                )
            }
            content()
        }
    }
}
