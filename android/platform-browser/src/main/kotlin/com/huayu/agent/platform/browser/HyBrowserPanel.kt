package com.huayu.agent.platform.browser

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnDropdownDivider
import com.huayu.agent.design.DawnDropdownMenu
import com.huayu.agent.design.DawnDropdownMenuItem
import com.huayu.agent.design.DawnEmptyState
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnSpacing
import com.huayu.agent.design.DawnTextStyles
import kotlinx.coroutines.launch

/**
 * Compact WorkBuddy-mobile-aligned Jetpack Compose `HyBrowser` panel styled exclusively with
 * authoritative `DawnUI` tokens.
 *
 * Uses a single 52dp top bar (`Back | Borderless Address Pill + Reload | Overflow Menu`) above
 * a full-bleed `WebView` viewport. Attaches the live `WebView` from [engine] with zero reload when
 * transitioning from [HyBrowserMode.Headless] to [HyBrowserMode.Headed] (including automatic
 * `Needs you` promotions).
 */
@Composable
fun HyBrowserPanel(
    engine: HyWebViewEngine,
    modifier: Modifier = Modifier,
    onSnapshotCaptured: ((HyObservationSnapshot) -> Unit)? = null,
    onResumeFromNeedsYou: ((String) -> Unit)? = null,
) {
    val tabs by engine.tabsState.collectAsState()
    val activeNeedsYou by engine.activeNeedsYou.collectAsState()
    val activeTab = tabs.firstOrNull { it.isActive } ?: tabs.firstOrNull()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var addressInput by remember {
        mutableStateOf(activeTab?.url?.takeIf { it.isNotBlank() && it != "about:blank" }.orEmpty())
    }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var snapshotBusy by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    val invalidUrlMsg = stringResource(R.string.hy_browser_error_invalid_url)
    val unavailableMsg = stringResource(R.string.hy_browser_error_unavailable)
    val headedLabel = stringResource(R.string.hy_browser_mode_headed)
    val headlessLabel = stringResource(R.string.hy_browser_mode_headless)
    val defaultTabLabel = stringResource(R.string.hy_browser_tab_default)
    val urlLabel = stringResource(R.string.hy_browser_url_label)
    val urlPlaceholder = stringResource(R.string.hy_browser_url_placeholder)
    val backDesc = stringResource(R.string.hy_browser_action_back)
    val forwardLabel = stringResource(R.string.hy_browser_action_forward)
    val reloadDesc = stringResource(R.string.hy_browser_action_reload)
    val moreDesc = stringResource(R.string.hy_browser_action_more)
    val snapshotLabel = stringResource(R.string.hy_browser_action_snapshot)
    val newTabLabel = stringResource(R.string.hy_browser_action_new_tab)
    val closeTabLabel = stringResource(R.string.hy_browser_action_close_tab)
    val loadingLabel = stringResource(R.string.hy_browser_loading)

    LaunchedEffect(activeTab?.tabId, activeTab?.url) {
        val url = activeTab?.url.orEmpty()
        addressInput = if (url.isNotBlank() && url != "about:blank") url else ""
    }

    fun navigateToInput() {
        val trimmed = addressInput.trim()
        if (trimmed.isEmpty()) return
        val normalized = if (
            trimmed.startsWith("http://") ||
            trimmed.startsWith("https://") ||
            trimmed == "about:blank"
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        if (!HyBrowserCookiePool.isAllowedNavigationUrl(normalized)) {
            inlineError = invalidUrlMsg
            return
        }
        inlineError = null
        focusManager.clearFocus()
        scope.launch {
            val result = engine.open(
                HyBrowserCommand.Open(
                    url = normalized,
                    tabId = activeTab?.tabId,
                    mode = activeTab?.mode ?: HyBrowserMode.Headed,
                ),
            )
            if (!result.ok) {
                inlineError = result.problem?.detail ?: unavailableMsg
            }
        }
    }

    fun captureSnapshot() {
        val tabId = activeTab?.tabId ?: return
        if (snapshotBusy) return
        snapshotBusy = true
        scope.launch {
            try {
                val res = engine.snapshot(HyBrowserCommand.Snapshot(tabId = tabId))
                if (res.ok && res.value != null) {
                    onSnapshotCaptured?.invoke(res.value)
                } else {
                    inlineError = res.problem?.detail ?: unavailableMsg
                }
            } finally {
                snapshotBusy = false
            }
        }
    }

    fun openNewTab() {
        scope.launch {
            engine.open(
                HyBrowserCommand.Open(
                    url = "about:blank",
                    mode = HyBrowserMode.Headed,
                ),
            )
        }
    }

    val capsuleBg by animateColorAsState(
        targetValue = if (inlineError != null) DawnPalette.errorBg() else DawnPalette.bgSurfaceSubtle(),
        animationSpec = tween(DawnMotion.COLOR_TRANSITION_MS),
        label = "hy_browser_capsule_bg",
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DawnPalette.bgSurface()),
    ) {
        // Single-row 52dp compact top bar: Back | Borderless URL capsule (with Reload) | Overflow menu.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DawnSpacing.rowMinHeight),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = DawnSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HyBrowserIconButton(
                    icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = backDesc,
                    enabled = activeTab?.canGoBack == true,
                    onClick = { activeTab?.let { engine.goBack(it.tabId) } },
                )

                // Borderless rounded address capsule with embedded Refresh icon; IME Go navigates.
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(RoundedCornerShape(DawnCorners.pill))
                        .background(capsuleBg)
                        .padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (addressInput.isEmpty()) {
                            Text(
                                text = urlPlaceholder,
                                style = DawnTextStyles.body,
                                color = DawnPalette.textMuted(),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = addressInput,
                            onValueChange = {
                                addressInput = it
                                if (inlineError != null) inlineError = null
                            },
                            singleLine = true,
                            textStyle = DawnTextStyles.body.copy(color = DawnPalette.textPrimary()),
                            cursorBrush = SolidColor(DawnPalette.accent()),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = { navigateToInput() },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = urlLabel },
                        )
                    }

                    HyBrowserIconButton(
                        icon = Icons.Outlined.Refresh,
                        contentDescription = reloadDesc,
                        enabled = activeTab != null,
                        tint = DawnPalette.textSecondary(),
                        buttonSize = 30.dp,
                        iconSize = 18.dp,
                        onClick = { activeTab?.let { engine.reload(it.tabId) } },
                    )
                }

                Box {
                    HyBrowserIconButton(
                        icon = Icons.Outlined.MoreHoriz,
                        contentDescription = moreDesc,
                        enabled = true,
                        onClick = { menuExpanded = true },
                    )
                    DawnDropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DawnDropdownMenuItem(
                            text = headedLabel,
                            icon = Icons.Outlined.Visibility,
                            enabled = activeTab != null,
                            selected = activeTab?.mode == HyBrowserMode.Headed,
                            onClick = {
                                menuExpanded = false
                                activeTab?.let { engine.setTabMode(it.tabId, HyBrowserMode.Headed) }
                            },
                        )
                        DawnDropdownMenuItem(
                            text = headlessLabel,
                            icon = Icons.Outlined.VisibilityOff,
                            enabled = activeTab != null,
                            selected = activeTab?.mode == HyBrowserMode.Headless,
                            onClick = {
                                menuExpanded = false
                                activeTab?.let { engine.setTabMode(it.tabId, HyBrowserMode.Headless) }
                            },
                        )
                        DawnDropdownDivider()
                        DawnDropdownMenuItem(
                            text = if (snapshotBusy) loadingLabel else snapshotLabel,
                            icon = Icons.Outlined.DocumentScanner,
                            enabled = activeTab != null && !snapshotBusy,
                            onClick = {
                                menuExpanded = false
                                captureSnapshot()
                            },
                        )
                        DawnDropdownMenuItem(
                            text = newTabLabel,
                            icon = Icons.Outlined.Add,
                            onClick = {
                                menuExpanded = false
                                openNewTab()
                            },
                        )
                        if (activeTab?.canGoForward == true) {
                            DawnDropdownMenuItem(
                                text = forwardLabel,
                                icon = Icons.AutoMirrored.Outlined.ArrowForward,
                                onClick = {
                                    menuExpanded = false
                                    engine.goForward(activeTab.tabId)
                                },
                            )
                        }
                        if (tabs.size > 1) {
                            DawnDropdownDivider()
                            tabs.forEach { tab ->
                                val isActive = tab.tabId == activeTab?.tabId
                                DawnDropdownMenuItem(
                                    text = tab.title.ifBlank { defaultTabLabel },
                                    selected = isActive,
                                    onClick = {
                                        menuExpanded = false
                                        scope.launch {
                                            engine.tabs(
                                                HyBrowserCommand.Tabs(
                                                    action = HyBrowserCommand.Tabs.TabAction.Switch,
                                                    tabId = tab.tabId,
                                                ),
                                            )
                                        }
                                    },
                                )
                            }
                            if (activeTab != null) {
                                DawnDropdownMenuItem(
                                    text = closeTabLabel,
                                    icon = Icons.Outlined.Close,
                                    destructive = true,
                                    onClick = {
                                        menuExpanded = false
                                        scope.launch {
                                            engine.tabs(
                                                HyBrowserCommand.Tabs(
                                                    action = HyBrowserCommand.Tabs.TabAction.Close,
                                                    tabId = activeTab.tabId,
                                                ),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (activeTab?.isLoading == true) {
                LinearProgressIndicator(
                    color = DawnPalette.accent(),
                    trackColor = Color.Transparent,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(2.dp),
                )
            } else {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = DawnPalette.subtleDivider(),
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }

        DawnInlineErrorBanner(
            message = inlineError,
            onDismiss = { inlineError = null },
            modifier = Modifier.padding(horizontal = DawnSpacing.md, vertical = DawnSpacing.xs),
        )

        // Automatic Needs you handoff banner (login / 2FA / human verification).
        val pendingGate = activeNeedsYou?.takeIf { activeTab == null || it.tabId == activeTab.tabId }
        if (pendingGate != null) {
            val gateText = when (pendingGate.reason) {
                HyNeedsYouReason.LoginRequired -> stringResource(R.string.hy_browser_needs_you_login)
                HyNeedsYouReason.TwoFactorRequired -> stringResource(R.string.hy_browser_needs_you_2fa)
                HyNeedsYouReason.HumanVerificationRequired,
                HyNeedsYouReason.CaptchaDetected,
                -> stringResource(R.string.hy_browser_needs_you_challenge)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DawnSpacing.md, vertical = 6.dp)
                    .clip(RoundedCornerShape(DawnCorners.banner))
                    .background(DawnPalette.warningSoft())
                    .padding(horizontal = DawnSpacing.md, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Shield,
                    contentDescription = null,
                    tint = DawnPalette.warning(),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = gateText,
                    style = DawnTextStyles.inlineBanner,
                    color = DawnPalette.textPrimary(),
                    modifier = Modifier.weight(1f),
                )
                DawnActionButton(
                    text = stringResource(R.string.hy_browser_action_resume),
                    onClick = {
                        engine.resumeFromNeedsYou(pendingGate.tabId)
                        onResumeFromNeedsYou?.invoke(pendingGate.tabId)
                    },
                )
            }
        }

        // Full-bleed WebView viewport or borderless headless status empty state.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(DawnPalette.bgCanvas()),
        ) {
            if (activeTab == null || activeTab.mode == HyBrowserMode.Headless) {
                DawnEmptyState(
                    icon = Icons.Outlined.VisibilityOff,
                    title = stringResource(R.string.hy_browser_headless_title),
                    subtitle = stringResource(R.string.hy_browser_headless_subtitle),
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    if (activeTab != null) {
                        DawnActionButton(
                            text = headedLabel,
                            onClick = { engine.setTabMode(activeTab.tabId, HyBrowserMode.Headed) },
                        )
                    }
                }
            } else {
                val hostContainerRef = remember { mutableStateOf<FrameLayout?>(null) }
                AndroidView(
                    factory = { ctx ->
                        FrameLayout(ctx).also { hostContainerRef.value = it }
                    },
                    update = { container ->
                        val liveWebView = engine.acquireWebViewForHost(activeTab.tabId, container)
                        if (liveWebView != null && (container.childCount != 1 || container.getChildAt(0) !== liveWebView)) {
                            container.removeAllViews()
                            container.addView(
                                liveWebView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                DisposableEffect(activeTab.tabId) {
                    onDispose {
                        hostContainerRef.value?.removeAllViews()
                    }
                }
            }
        }
    }
}

@Composable
private fun HyBrowserIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = DawnPalette.textPrimary(),
    buttonSize: androidx.compose.ui.unit.Dp = 36.dp,
    iconSize: androidx.compose.ui.unit.Dp = 20.dp,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) DawnMotion.PRESS_SCALE_CHIP else 1f,
        animationSpec = DawnMotion.pressScaleSpec(),
        label = "hy_browser_icon_scale",
    )
    Box(
        modifier = modifier
            .size(buttonSize)
            .scale(scale)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else DawnPalette.textMuted().copy(alpha = 0.45f),
            modifier = Modifier.size(iconSize),
        )
    }
}
