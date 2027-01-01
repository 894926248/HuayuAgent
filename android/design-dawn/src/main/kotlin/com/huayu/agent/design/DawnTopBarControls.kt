package com.huayu.agent.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Unified DawnUI top-bar action capsule shared across HuayuAgent feature screens.
 */
@Composable
fun DawnTopBarActionPill(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val isDark = DawnPalette.isDark()
    Surface(
        shape = CircleShape,
        color = DawnPalette.floatingPillBg(),
        border = if (isDark) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.06f)) else null,
        tonalElevation = 0.dp,
        modifier = modifier
            .height(40.dp)
            .dawnSoftShadow(elevation = 6.dp, shape = CircleShape, isDark = isDark),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
fun DawnTopBarActionDivider(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .padding(horizontal = 1.dp)
            .width(0.75.dp)
            .height(14.dp)
            .background(DawnPalette.hairline().copy(alpha = 0.85f)),
    )
}

@Composable
fun DawnTopBarIconSlot(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
    iconSize: Dp = 19.dp,
) {
    val effectiveTint = if (enabled) {
        tint
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
    }
    Box(
        modifier = modifier
            .size(width = 34.dp, height = 30.dp)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = effectiveTint,
            modifier = Modifier.size(iconSize),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DawnTopBarCustomSlot(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    }
    Box(
        modifier = modifier
            .size(width = 34.dp, height = 30.dp)
            .clip(CircleShape)
            .then(clickModifier),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
fun DawnTopBarBrandMark(
    title: String,
    modifier: Modifier = Modifier,
    leadingBadge: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (leadingBadge != null) {
            leadingBadge()
        }
        Text(
            text = title,
            style = DawnTextStyles.brandTitle,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact content-hugging segmented pill for secondary filter rows.
 */
@Composable
fun <T> DawnCompactSegmentedPill(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val trackBg = DawnPalette.trackBg()
    val hairline = DawnPalette.hairline()
    val pillBg = DawnPalette.pillSurface()
    val fgSelected = MaterialTheme.colorScheme.onSurface
    val fgMuted = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(DawnCorners.pill))
            .background(trackBg)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val itemBg by animateColorAsState(
                targetValue = if (isSelected) pillBg else Color.Transparent,
                animationSpec = tween(DawnMotion.STATE_MORPH_MS),
                label = "dawn_compact_seg_bg",
            )
            val itemFg by animateColorAsState(
                targetValue = if (isSelected) fgSelected else fgMuted,
                animationSpec = tween(DawnMotion.STATE_MORPH_MS),
                label = "dawn_compact_seg_fg",
            )
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(DawnCorners.pill))
                    .background(itemBg)
                    .clickable(enabled = enabled, role = Role.Tab) { onSelect(option) }
                    .padding(horizontal = 12.dp),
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
                    color = if (enabled) itemFg else itemFg.copy(alpha = 0.45f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
