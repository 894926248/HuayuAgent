package com.huayu.agent.design

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * WorkBuddy-mobile-aligned borderless DawnUI surface primitives.
 * Prioritizes soft surface layering, airy whitespace, subtle elevation in light mode,
 * and crisp low-contrast hairlines only where needed in dark mode.
 */

internal fun Modifier.dawnSoftShadow(
    elevation: Dp,
    shape: androidx.compose.ui.graphics.Shape,
    isDark: Boolean,
    ambientAlpha: Float = 0.055f,
    spotAlpha: Float = 0.07f,
): Modifier = if (isDark || elevation <= 0.dp) {
    this
} else {
    shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = Color.Black.copy(alpha = ambientAlpha),
        spotColor = Color.Black.copy(alpha = spotAlpha),
    )
}

/**
 * Borderless clickable project/workspace selector matching WorkBuddy mobile's top-left
 * sub-label (`📁 项目 ›`). Zero capsule background or border clutter.
 */
@Composable
fun DawnProjectPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector = Icons.Outlined.Folder,
    compact: Boolean = false,
    enabled: Boolean = true,
) {
    val switchDesc = stringResource(R.string.dawn_action_switch_project)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_GHOST else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_project_pill_scale",
    )
    val fgColor = DawnPalette.textSecondary()

    Row(
        modifier = modifier
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.chip))
            .semantics { contentDescription = "$switchDesc: $label" }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 0.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = leadingIcon,
            contentDescription = null,
            tint = DawnPalette.textSecondary(),
            modifier = Modifier.size(if (compact) 13.dp else 14.dp),
        )
        Text(
            text = label,
            style = DawnTextStyles.captionText.copy(
                fontSize = if (compact) 12.5.sp else 13.sp,
                lineHeight = 16.sp,
            ),
            color = fgColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            imageVector = Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = DawnPalette.textMuted(),
            modifier = Modifier.size(if (compact) 14.dp else 15.dp),
        )
    }
}

/**
 * Floating top bar aligned 1:1 with WorkBuddy mobile:
 * - Left: 40dp circular floating menu pill (`( = )` staggered two-bar icon, zero border in light mode)
 * - Immediately next to it: two clean borderless lines (`title` + clickable `📁 项目 ›`)
 * - Right: merged 40dp floating capsule holding 1-2 icon actions
 * Zero bottom divider and zero color-block capsules around the project label.
 */
@Composable
fun DawnFloatingTopBar(
    title: String,
    onMenuClick: () -> Unit,
    modifier: Modifier = Modifier,
    projectLabel: String? = null,
    onProjectClick: (() -> Unit)? = null,
    menuIcon: ImageVector? = null,
    menuContentDescription: String? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingActions: (@Composable RowScope.() -> Unit)? = null,
) {
    val isDark = DawnPalette.isDark()
    val pillBg = DawnPalette.floatingPillBg()
    val hairlineBorder = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null
    val resolvedMenuDesc = menuContentDescription ?: stringResource(R.string.dawn_action_menu)
    val menuInteraction = remember { MutableInteractionSource() }
    val menuPressed by menuInteraction.collectIsPressedAsState()
    val menuScale by animateFloatAsState(
        targetValue = if (menuPressed) DawnMotion.PRESS_SCALE_CHIP else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_floating_menu_scale",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = DawnSpacing.screenH, vertical = DawnSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = pillBg,
            border = hairlineBorder,
            tonalElevation = 0.dp,
            modifier = Modifier
                .size(40.dp)
                .scale(menuScale)
                .dawnSoftShadow(elevation = 6.dp, shape = CircleShape, isDark = isDark)
                .clip(CircleShape)
                .clickable(
                    role = Role.Button,
                    interactionSource = menuInteraction,
                    indication = null,
                    onClick = onMenuClick,
                ),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (menuIcon != null) {
                    Icon(
                        imageVector = menuIcon,
                        contentDescription = resolvedMenuDesc,
                        tint = DawnPalette.textPrimary(),
                        modifier = Modifier.size(20.dp),
                    )
                } else {
                    val strokeColor = DawnPalette.textPrimary()
                    Canvas(
                        modifier = Modifier
                            .size(16.dp)
                            .semantics { contentDescription = resolvedMenuDesc },
                    ) {
                        val strokePx = 1.9.dp.toPx()
                        drawLine(
                            color = strokeColor,
                            start = Offset(x = 1.dp.toPx(), y = size.height * 0.34f),
                            end = Offset(x = size.width - 1.dp.toPx(), y = size.height * 0.34f),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = strokeColor,
                            start = Offset(x = 1.dp.toPx(), y = size.height * 0.68f),
                            end = Offset(x = size.width * 0.62f, y = size.height * 0.68f),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (leadingContent != null) {
                leadingContent()
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = DawnTextStyles.pageTitle.copy(
                            fontSize = 16.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = DawnPalette.textPrimary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!projectLabel.isNullOrBlank()) {
                        if (onProjectClick != null) {
                            DawnProjectPill(
                                label = projectLabel,
                                onClick = onProjectClick,
                                compact = true,
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Folder,
                                    contentDescription = null,
                                    tint = DawnPalette.textSecondary(),
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = projectLabel,
                                    style = DawnTextStyles.captionText.copy(fontSize = 12.5.sp),
                                    color = DawnPalette.textSecondary(),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (trailingActions != null) {
            Surface(
                shape = CircleShape,
                color = pillBg,
                border = hairlineBorder,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .height(40.dp)
                    .dawnSoftShadow(elevation = 6.dp, shape = CircleShape, isDark = isDark),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = trailingActions,
                )
            }
        }
    }
}

/**
 * Clean secondary/top-level page bar with optional floating circular white/dark buttons
 * matching WorkBuddy mobile (staggered two-bar menu left, centered title, circular action right).
 */
@Composable
fun DawnPageTopBar(
    title: String,
    modifier: Modifier = Modifier,
    navigationIcon: ImageVector? = Icons.AutoMirrored.Outlined.ArrowBack,
    navigationContentDescription: String? = null,
    onNavigationClick: (() -> Unit)? = null,
    centered: Boolean = false,
    floatingControls: Boolean = false,
    useStaggeredMenuGlyph: Boolean = false,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    val resolvedNavDesc = navigationContentDescription ?: stringResource(R.string.dawn_action_back)
    val isDark = DawnPalette.isDark()
    val pillBg = DawnPalette.floatingPillBg()
    val hairlineBorder = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = DawnSpacing.screenH),
        contentAlignment = Alignment.Center,
    ) {
        if (centered) {
            Text(
                text = title,
                style = DawnTextStyles.pageTitle.copy(fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold),
                color = DawnPalette.textPrimary(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 56.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (leadingContent != null) {
                leadingContent()
            } else if (onNavigationClick != null && (navigationIcon != null || useStaggeredMenuGlyph)) {
                val navContent: @Composable () -> Unit = {
                    Box(contentAlignment = Alignment.Center) {
                        if (useStaggeredMenuGlyph) {
                            val strokeColor = DawnPalette.textPrimary()
                            Canvas(
                                modifier = Modifier
                                    .size(16.dp)
                                    .semantics { contentDescription = resolvedNavDesc },
                            ) {
                                val strokePx = 1.9.dp.toPx()
                                drawLine(
                                    color = strokeColor,
                                    start = Offset(x = 1.dp.toPx(), y = size.height * 0.34f),
                                    end = Offset(x = size.width - 1.dp.toPx(), y = size.height * 0.34f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round,
                                )
                                drawLine(
                                    color = strokeColor,
                                    start = Offset(x = 1.dp.toPx(), y = size.height * 0.68f),
                                    end = Offset(x = size.width * 0.62f, y = size.height * 0.68f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round,
                                )
                            }
                        } else if (navigationIcon != null) {
                            Icon(
                                imageVector = navigationIcon,
                                contentDescription = resolvedNavDesc,
                                tint = DawnPalette.textPrimary(),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
                if (floatingControls) {
                    Surface(
                        shape = CircleShape,
                        color = pillBg,
                        border = hairlineBorder,
                        tonalElevation = 0.dp,
                        modifier = Modifier
                            .size(40.dp)
                            .dawnSoftShadow(elevation = 6.dp, shape = CircleShape, isDark = isDark)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onNavigationClick),
                        content = navContent,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onNavigationClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        navContent()
                    }
                }
            } else if (centered) {
                Spacer(modifier = Modifier.size(40.dp))
            }

            if (!centered) {
                Text(
                    text = title,
                    style = DawnTextStyles.pageTitle,
                    color = DawnPalette.textPrimary(),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            if (trailingAction != null) {
                trailingAction()
            } else if (centered) {
                Spacer(modifier = Modifier.size(40.dp))
            }
        }
    }
}

/**
 * Navigation item descriptor for [DawnBottomNavBar].
 */
@Immutable
data class DawnNavItem(
    val key: String,
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
    val badgeCount: Int = 0,
)

/**
 * Minimalist bottom navigation bar aligned with WorkBuddy mobile:
 * Only a 0.5dp top divider; NO heavy bright-blue background box behind the active tab.
 */
@Composable
fun DawnBottomNavBar(
    items: List<DawnNavItem>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    selectedTint: Color = DawnPalette.textPrimary(),
    unselectedTint: Color = DawnPalette.textMuted(),
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(DawnPalette.bgSurface()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(58.dp)
                .padding(horizontal = DawnSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEach { item ->
                val isSelected = item.key == selectedKey
                val interactionSource = remember { MutableInteractionSource() }
                val pressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if (pressed) DawnMotion.PRESS_SCALE_CHIP else 1f,
                    animationSpec = DawnMotion.pressScaleSpec(),
                    label = "dawn_nav_scale",
                )
                val tint by animateColorAsState(
                    targetValue = if (isSelected) selectedTint else unselectedTint,
                    animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                    label = "dawn_nav_tint",
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .scale(scale)
                        .clip(RoundedCornerShape(DawnCorners.control))
                        .clickable(
                            role = Role.Tab,
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onSelect(item.key) },
                        ),
                    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Icon(
                            imageVector = if (isSelected) item.selectedIcon else item.icon,
                            contentDescription = item.label,
                            tint = tint,
                            modifier = Modifier.size(22.dp),
                        )
                        if (item.badgeCount > 0) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(DawnPalette.accent()),
                            )
                        }
                    }
                    Text(
                        text = item.label,
                        style = DawnTextStyles.microLabel.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = tint,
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
 * Borderless 16dp rounded surface group card with optional subtle header and footer text.
 */
@Composable
fun DawnSectionGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (!header.isNullOrBlank()) {
            Text(
                text = header,
                style = DawnTextStyles.sectionHeader,
                color = DawnPalette.textSecondary(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
            )
        }
        val groupShape = RoundedCornerShape(DawnCorners.groupCard)
        val isDark = DawnPalette.isDark()
        Surface(
            shape = groupShape,
            color = DawnPalette.bgSurface(),
            border = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.05f)) else null,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .dawnSoftShadow(
                    elevation = 2.dp,
                    shape = groupShape,
                    isDark = isDark,
                    ambientAlpha = 0.03f,
                    spotAlpha = 0.04f,
                )
                .clip(groupShape),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(groupShape),
                content = content,
            )
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                style = DawnTextStyles.captionText,
                color = DawnPalette.textMuted(),
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
            )
        }
    }
}

/**
 * Crisp 0.5dp inset divider inside [DawnSectionGroup].
 */
@Composable
fun DawnGroupDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = DawnSpacing.lg,
) {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = DawnPalette.subtleDivider().copy(alpha = if (DawnPalette.isDark()) 0.6f else 0.55f),
        modifier = modifier.padding(start = startIndent),
    )
}

/**
 * Borderless list row designed for [DawnSectionGroup] and clean sheets.
 * Enforces single-line titles with ellipsis to prevent vertical character wrapping.
 */
@Composable
fun DawnListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    showDivider: Boolean = false,
    dividerStartIndent: Dp = DawnSpacing.lg,
    onClick: (() -> Unit)? = null,
) {
    val titleColor = when {
        !enabled -> DawnPalette.textMuted()
        destructive -> DawnPalette.errorFg()
        else -> DawnPalette.textPrimary()
    }
    val clickModifier = if (onClick != null) {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    } else {
        Modifier
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = DawnSpacing.rowMinHeight)
                .then(clickModifier)
                .padding(horizontal = DawnSpacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DawnSpacing.md),
        ) {
            if (leading != null) {
                leading()
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = DawnTextStyles.rowTitle,
                    color = titleColor,
                    maxLines = 1,
                    softWrap = false,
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
            if (trailing != null) {
                trailing()
            }
            if (showChevron) {
                Icon(
                    imageVector = Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = DawnPalette.textMuted(),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (showDivider) {
            DawnGroupDivider(startIndent = dividerStartIndent)
        }
    }
}

/**
 * Lightweight inline model chip (e.g., `Auto ⌄`) designed for [DawnComposerCapsule]'s `leadingSlot`.
 */
@Composable
fun DawnModelChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_CHIP else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_model_chip_scale",
    )

    Row(
        modifier = modifier
            .height(30.dp)
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.pill))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = if (enabled) DawnPalette.textPrimary() else DawnPalette.textMuted(),
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = label,
            style = DawnTextStyles.controlLabelMedium,
            color = if (enabled) DawnPalette.textPrimary() else DawnPalette.textMuted(),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            imageVector = Icons.Outlined.KeyboardArrowDown,
            contentDescription = null,
            tint = DawnPalette.textMuted(),
            modifier = Modifier.size(15.dp),
        )
    }
}

/**
 * Floating 24dp-corner chat composer capsule aligned with WorkBuddy mobile.
 * Light mode uses soft elevation shadow; dark mode uses a restrained 0.5dp hairline.
 * Apply `imePadding()` from the caller to keep keyboard handling under screen control.
 */
@Composable
fun DawnComposerCapsule(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    onStop: (() -> Unit)? = null,
    onAttachClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    topSlot: (@Composable () -> Unit)? = null,
    leadingSlot: (@Composable RowScope.() -> Unit)? = null,
    trailingSlot: (@Composable RowScope.() -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val isDark = DawnPalette.isDark()
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val canSend = enabled && value.isNotBlank()
    val shape = RoundedCornerShape(DawnCorners.composer)
    val darkBorderColor by animateColorAsState(
        targetValue = if (focused) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f),
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "dawn_composer_border",
    )
    val actionInteraction = remember { MutableInteractionSource() }
    val actionPressed by actionInteraction.collectIsPressedAsState()
    val showActionCircle = isStreaming || canSend
    val actionScale by animateFloatAsState(
        targetValue = if (actionPressed && showActionCircle) DawnMotion.PRESS_SCALE_PRIMARY else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_composer_action_scale",
    )
    val circleBg = DawnPalette.actionCircleBg()
    val circleFg = DawnPalette.actionCircleFg()
    val sendDesc = stringResource(R.string.dawn_action_send)
    val stopDesc = stringResource(R.string.dawn_action_stop)
    val attachDesc = stringResource(R.string.dawn_action_attach)

    Surface(
        shape = shape,
        color = DawnPalette.floatingPillBg(),
        border = if (isDark) BorderStroke(0.5.dp, darkBorderColor) else null,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .dawnSoftShadow(
                elevation = 8.dp,
                shape = shape,
                isDark = isDark,
                ambientAlpha = 0.055f,
                spotAlpha = 0.065f,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 12.dp, top = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (topSlot != null) {
                topSlot()
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 24.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = DawnTextStyles.bodyText.copy(fontSize = 15.5.sp),
                        color = DawnPalette.textMuted(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    minLines = 1,
                    maxLines = 6,
                    interactionSource = interactionSource,
                    keyboardOptions = keyboardOptions,
                    keyboardActions = keyboardActions,
                    textStyle = DawnTextStyles.bodyText.copy(
                        fontSize = 15.5.sp,
                        color = DawnPalette.textPrimary(),
                    ),
                    cursorBrush = SolidColor(DawnPalette.accent()),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (leadingSlot != null) {
                    leadingSlot()
                }
                Spacer(modifier = Modifier.weight(1f))
                if (trailingSlot != null) {
                    trailingSlot()
                }
                if (onAttachClick != null) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(
                                enabled = enabled,
                                role = Role.Button,
                                onClick = onAttachClick,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = attachDesc,
                            tint = DawnPalette.textPrimary().copy(alpha = if (enabled) 0.9f else 0.4f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                AnimatedVisibility(
                    visible = showActionCircle,
                    enter = fadeIn(tween(DawnMotion.STATE_MORPH_MS)) +
                        scaleIn(initialScale = 0.72f, animationSpec = tween(DawnMotion.STATE_MORPH_MS, easing = DawnMotion.SpringOvershoot)),
                    exit = fadeOut(tween(DawnMotion.EXIT_FADE_MS)) +
                        scaleOut(targetScale = 0.72f, animationSpec = tween(DawnMotion.EXIT_FADE_MS)),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .scale(actionScale)
                            .clip(CircleShape)
                            .background(circleBg)
                            .clickable(
                                enabled = showActionCircle,
                                role = Role.Button,
                                interactionSource = actionInteraction,
                                indication = null,
                                onClick = {
                                    if (isStreaming) {
                                        onStop?.invoke()
                                    } else {
                                        onSend()
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isStreaming) {
                            Box(
                                modifier = Modifier
                                    .size(11.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(circleFg)
                                    .semantics { contentDescription = stopDesc },
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.ArrowUpward,
                                contentDescription = sendDesc,
                                tint = circleFg,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Minimal borderless collapsible process toggle row (`2 次任务进程 ›`).
 * Collapsed by default with smooth vertical reveal.
 */
@Composable
fun DawnProcessToggleRow(
    label: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    count: Int? = null,
    isActive: Boolean = false,
    dotColor: Color = if (isActive) DawnPalette.accent() else DawnPalette.textMuted(),
    leadingIcon: ImageVector? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(DawnMotion.STATE_MORPH_MS, easing = DawnMotion.CrispOut),
        label = "dawn_process_chevron",
    )
    val stateDesc = stringResource(
        if (expanded) R.string.dawn_action_collapse else R.string.dawn_action_expand,
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(DawnCorners.chip))
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(horizontal = 2.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = if (isActive) DawnPalette.textPrimary() else DawnPalette.textSecondary(),
                    modifier = Modifier.size(15.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            Text(
                text = label,
                style = DawnTextStyles.captionText.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = DawnPalette.textSecondary(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (count != null) {
                Text(
                    text = count.toString(),
                    style = DawnTextStyles.badgeText,
                    color = DawnPalette.textMuted(),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = stateDesc,
                tint = DawnPalette.textMuted(),
                modifier = Modifier
                    .size(15.dp)
                    .rotate(chevronRotation),
            )
        }

        if (content != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(DawnMotion.BANNER_ENTER_MS, easing = DawnMotion.CrispOut)) +
                    fadeIn(tween(DawnMotion.STATE_MORPH_MS)),
                exit = shrinkVertically(tween(DawnMotion.BANNER_EXIT_MS)) +
                    fadeOut(tween(DawnMotion.EXIT_FADE_MS)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    content = content,
                )
            }
        }
    }
}

enum class DawnChecklistStatus {
    Pending,
    Running,
    Completed,
    Failed,
}

@Immutable
data class DawnToolChecklistItem(
    val id: String,
    val label: String,
    val status: DawnChecklistStatus,
    val detail: String? = null,
)

/**
 * Lightly framed tool execution checklist card aligned with WorkBuddy mobile.
 */
@Composable
fun DawnToolChecklistCard(
    items: List<DawnToolChecklistItem>,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 220.dp,
) {
    if (items.isEmpty()) return
    val shape = RoundedCornerShape(DawnCorners.tile)
    val isDark = DawnPalette.isDark()

    Surface(
        shape = shape,
        color = DawnPalette.bgSurface(),
        border = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .dawnSoftShadow(elevation = 2.dp, shape = shape, isDark = isDark, ambientAlpha = 0.03f, spotAlpha = 0.04f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items.forEach { item ->
                val textColor = when (item.status) {
                    DawnChecklistStatus.Completed -> DawnPalette.textSecondary()
                    DawnChecklistStatus.Running -> DawnPalette.textPrimary()
                    DawnChecklistStatus.Pending -> DawnPalette.textMuted()
                    DawnChecklistStatus.Failed -> DawnPalette.errorFg()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (item.status) {
                        DawnChecklistStatus.Completed -> Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = DawnPalette.success(),
                            modifier = Modifier.size(15.dp),
                        )

                        DawnChecklistStatus.Running -> CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 1.6.dp,
                            color = DawnPalette.textMuted(),
                        )

                        DawnChecklistStatus.Pending -> Icon(
                            imageVector = Icons.Outlined.RadioButtonUnchecked,
                            contentDescription = null,
                            tint = DawnPalette.textMuted(),
                            modifier = Modifier.size(15.dp),
                        )

                        DawnChecklistStatus.Failed -> Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = DawnPalette.errorFg(),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Text(
                        text = item.label,
                        style = DawnTextStyles.captionText.copy(fontSize = 13.sp),
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!item.detail.isNullOrBlank()) {
                        Text(
                            text = item.detail,
                            style = DawnTextStyles.microLabel,
                            color = DawnPalette.textMuted(),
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
 * Soft-gray attachment quick tile (e.g., Camera / Photo / File) aligned with WorkBuddy mobile's `+` sheet.
 */
@Composable
fun DawnAttachmentTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_CHIP else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "dawn_attach_tile_scale",
    )

    Column(
        modifier = modifier
            .height(76.dp)
            .scale(scale)
            .clip(RoundedCornerShape(DawnCorners.tile))
            .background(DawnPalette.bgSurfaceSubtle())
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) DawnPalette.textPrimary() else DawnPalette.textMuted(),
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = label,
            style = DawnTextStyles.compactLabel,
            color = if (enabled) DawnPalette.textPrimary() else DawnPalette.textMuted(),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

enum class DawnFileKind {
    PDF,
    MD,
    CODE,
    DIFF,
    IMG,
    SHEET,
    ARCHIVE,
    OTHER,
}

/**
 * Clean bare linear file-type icon — zero square background blocks.
 */
@Composable
fun DawnFileBadgeIcon(
    kind: DawnFileKind,
    modifier: Modifier = Modifier,
    label: String? = null,
    size: Dp = 24.dp,
) {
    val icon = when (kind) {
        DawnFileKind.CODE -> Icons.Outlined.Code
        DawnFileKind.IMG -> Icons.Outlined.Image
        DawnFileKind.SHEET -> Icons.Outlined.TableChart
        DawnFileKind.ARCHIVE -> Icons.Outlined.FolderZip
        else -> Icons.Outlined.Description
    }
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = DawnPalette.textPrimary().copy(alpha = 0.85f),
            modifier = Modifier.size(size.coerceAtMost(22.dp)),
        )
    }
}

/**
 * Horizontally scrollable natural-width chip row.
 * Never applies `weight(1f)` so Chinese labels remain readable on a single line.
 */
@Composable
fun <T> DawnScrollableChipRow(
    options: List<T>,
    selected: T?,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = DawnSpacing.screenH),
    useAccentSelection: Boolean = false,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(DawnSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_CHIP else 1f,
                animationSpec = DawnMotion.pressScaleSpec(),
                label = "dawn_scroll_chip_scale",
            )
            val targetBg = when {
                isSelected -> DawnPalette.actionCircleBg()
                else -> DawnPalette.bgSurfaceSubtle()
            }
            val targetFg = when {
                !enabled -> DawnPalette.textMuted()
                isSelected -> DawnPalette.actionCircleFg()
                else -> DawnPalette.textSecondary()
            }
            val bg by animateColorAsState(
                targetValue = targetBg,
                animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                label = "dawn_scroll_chip_bg",
            )

            Box(
                modifier = Modifier
                    .height(32.dp)
                    .scale(scale)
                    .clip(RoundedCornerShape(DawnCorners.pill))
                    .background(bg)
                    .clickable(
                        enabled = enabled,
                        role = Role.Button,
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = { onSelect(option) },
                    )
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = labelOf(option),
                    style = DawnTextStyles.compactLabel.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = targetFg,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

enum class DawnBadgeTone {
    Neutral,
    Info,
    Success,
    Warning,
    Danger,
}

/**
 * Clean borderless inline status indicator (optional 6dp dot + text).
 * Eliminates distracting colored capsule blobs while keeping semantic clarity.
 */
@Composable
fun DawnStatusBadge(
    text: String,
    tone: DawnBadgeTone = DawnBadgeTone.Neutral,
    modifier: Modifier = Modifier,
) {
    val dotColor: Color? = when (tone) {
        DawnBadgeTone.Neutral -> null
        DawnBadgeTone.Info -> DawnPalette.textPrimary().copy(alpha = 0.7f)
        DawnBadgeTone.Success -> DawnPalette.textPrimary().copy(alpha = 0.85f)
        DawnBadgeTone.Warning -> DawnPalette.textSecondary()
        DawnBadgeTone.Danger -> DawnPalette.errorFg().copy(alpha = 0.85f)
    }
    val fgColor = when (tone) {
        DawnBadgeTone.Neutral -> DawnPalette.textMuted()
        DawnBadgeTone.Info -> DawnPalette.textSecondary()
        DawnBadgeTone.Success -> DawnPalette.textSecondary()
        DawnBadgeTone.Warning -> DawnPalette.textSecondary()
        DawnBadgeTone.Danger -> DawnPalette.errorFg()
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
        Text(
            text = text,
            style = DawnTextStyles.captionText.copy(fontWeight = FontWeight.Medium),
            color = fgColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Clean airy empty state with bare linear icon (no heavy filled circle blob).
 */
@Composable
fun DawnEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DawnPalette.textMuted(),
            modifier = Modifier.size(28.dp),
        )
        Text(
            text = title,
            style = DawnTextStyles.heroGreeting,
            color = DawnPalette.textPrimary(),
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = DawnTextStyles.bodyText.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                color = DawnPalette.textSecondary(),
                textAlign = TextAlign.Center,
            )
        }
        if (content != null) {
            Spacer(modifier = Modifier.height(4.dp))
            content()
        }
    }
}

/**
 * Minimalist underline tab bar aligned with WorkBuddy mobile's library view.
 */
@Composable
fun <T> DawnUnderlineTabs(
    tabs: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = DawnSpacing.screenH),
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            val isSelected = tab == selected
            val textColor by animateColorAsState(
                targetValue = if (isSelected) DawnPalette.textPrimary() else DawnPalette.textMuted(),
                animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                label = "dawn_underline_tab_fg",
            )
            val indicatorColor by animateColorAsState(
                targetValue = if (isSelected) DawnPalette.textPrimary() else Color.Transparent,
                animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
                label = "dawn_underline_tab_bar",
            )

            Column(
                modifier = Modifier
                    .clickable(
                        role = Role.Tab,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelect(tab) },
                    )
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = labelOf(tab),
                    style = DawnTextStyles.rowTitle.copy(
                        fontSize = 14.5.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = textColor,
                    maxLines = 1,
                    softWrap = false,
                )
                Box(
                    modifier = Modifier
                        .width(22.dp)
                        .height(2.5.dp)
                        .clip(CircleShape)
                        .background(indicatorColor),
                )
            }
        }
    }
}

/**
 * Borderless soft-gray rounded search pill aligned with WorkBuddy mobile's library search bar.
 */
@Composable
fun DawnSearchPill(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val resolvedPlaceholder = placeholder ?: stringResource(R.string.dawn_search_placeholder)
    val clearDesc = stringResource(R.string.dawn_action_clear)
    val isDark = DawnPalette.isDark()
    val pillShape = RoundedCornerShape(DawnCorners.pill)
    val borderModifier = if (isDark) {
        Modifier.border(0.5.dp, Color.White.copy(alpha = 0.06f), pillShape)
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .dawnSoftShadow(elevation = 3.dp, shape = pillShape, isDark = isDark, ambientAlpha = 0.03f, spotAlpha = 0.04f)
            .clip(pillShape)
            .background(DawnPalette.bgSurface())
            .then(borderModifier)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = null,
            tint = DawnPalette.textMuted(),
            modifier = Modifier.size(18.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = resolvedPlaceholder,
                    style = DawnTextStyles.body,
                    color = DawnPalette.textMuted(),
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
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                textStyle = DawnTextStyles.body.copy(color = DawnPalette.textPrimary()),
                cursorBrush = SolidColor(DawnPalette.accent()),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty() && enabled) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = clearDesc,
                    tint = DawnPalette.textMuted(),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}
