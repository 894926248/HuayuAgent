package com.huayu.agent.platform.browser

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnCompactSegmentedPill
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.design.DawnTopBarActionDivider
import com.huayu.agent.design.DawnTopBarActionPill
import com.huayu.agent.design.DawnTopBarIconSlot
import kotlinx.coroutines.launch

/**
 * Headed Jetpack Compose `HyBrowser` panel styled exclusively with authoritative `DawnUI` tokens.
 *
 * Attaches the live `WebView` from [engine] with zero reload when transitioning from
 * [HyBrowserMode.Headless] to [HyBrowserMode.Headed] (including automatic `Needs you` promotions).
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

    var addressInput by remember { mutableStateOf(activeTab?.url ?: "https://example.com") }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var snapshotBusy by remember { mutableStateOf(false) }

    val invalidUrlMsg = stringResource(R.string.hy_browser_error_invalid_url)
    val unavailableMsg = stringResource(R.string.hy_browser_error_unavailable)
    val headedLabel = stringResource(R.string.hy_browser_mode_headed)
    val headlessLabel = stringResource(R.string.hy_browser_mode_headless)
    val defaultTabLabel = stringResource(R.string.hy_browser_tab_default)

    LaunchedEffect(activeTab?.tabId, activeTab?.url) {
        val url = activeTab?.url.orEmpty()
        if (url.isNotBlank() && url != "about:blank") {
            addressInput = url
        }
    }

    fun navigateToInput() {
        val trimmed = addressInput.trim()
        val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed == "about:blank") {
            trimmed
        } else {
            "https://$trimmed"
        }
        if (!HyBrowserCookiePool.isAllowedNavigationUrl(normalized)) {
            inlineError = invalidUrlMsg
            return
        }
        inlineError = null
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

    Surface(
        color = DawnPalette.current().surfaceLayer1,
        modifier = modifier.fillMaxSize(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar with mode segmented pill and navigation capsule.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.hy_browser_title),
                    style = DawnTextStyles.appBarTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.weight(1f))
                if (activeTab != null) {
                    DawnCompactSegmentedPill(
                        options = listOf(HyBrowserMode.Headed, HyBrowserMode.Headless),
                        selected = activeTab.mode,
                        labelOf = { mode -> if (mode == HyBrowserMode.Headed) headedLabel else headlessLabel },
                        onSelect = { targetMode ->
                            engine.setTabMode(activeTab.tabId, targetMode)
                        },
                    )
                }
                DawnTopBarActionPill {
                    DawnTopBarIconSlot(
                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.hy_browser_action_back),
                        enabled = activeTab?.canGoBack == true,
                        onClick = { activeTab?.let { engine.goBack(it.tabId) } },
                    )
                    DawnTopBarActionDivider()
                    DawnTopBarIconSlot(
                        icon = Icons.AutoMirrored.Outlined.ArrowForward,
                        contentDescription = stringResource(R.string.hy_browser_action_forward),
                        enabled = activeTab?.canGoForward == true,
                        onClick = { activeTab?.let { engine.goForward(it.tabId) } },
                    )
                    DawnTopBarActionDivider()
                    DawnTopBarIconSlot(
                        icon = Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.hy_browser_action_reload),
                        enabled = activeTab != null,
                        onClick = { activeTab?.let { engine.reload(it.tabId) } },
                    )
                }
            }

            // Address bar + Go / Snapshot actions.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DawnTextField(
                    value = addressInput,
                    onValueChange = {
                        addressInput = it
                        if (inlineError != null) inlineError = null
                    },
                    label = stringResource(R.string.hy_browser_url_label),
                    placeholder = stringResource(R.string.hy_browser_url_placeholder),
                    isError = inlineError != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { navigateToInput() }),
                    modifier = Modifier.weight(1f),
                )
                DawnActionButton(
                    text = stringResource(R.string.hy_browser_action_go),
                    onClick = { navigateToInput() },
                )
                DawnGhostButton(
                    text = stringResource(R.string.hy_browser_action_snapshot),
                    icon = Icons.Outlined.DocumentScanner,
                    loading = snapshotBusy,
                    enabled = activeTab != null,
                    onClick = {
                        val tabId = activeTab?.tabId ?: return@DawnGhostButton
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
                    },
                )
            }

            // Tab strip.
            if (tabs.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { tab ->
                        val isActive = tab.tabId == activeTab?.tabId
                        Surface(
                            color = if (isActive) DawnPalette.accentSoft() else DawnPalette.cardBg(),
                            shape = RoundedCornerShape(DawnCorners.chip),
                            border = BorderStroke(
                                0.75.dp,
                                if (isActive) DawnPalette.accent().copy(alpha = 0.5f) else DawnPalette.hairline(),
                            ),
                            modifier = Modifier.clickable {
                                scope.launch {
                                    engine.tabs(
                                        HyBrowserCommand.Tabs(
                                            action = HyBrowserCommand.Tabs.TabAction.Switch,
                                            tabId = tab.tabId,
                                        ),
                                    )
                                }
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = tab.title.ifBlank { defaultTabLabel },
                                    style = DawnTextStyles.compactLabel,
                                    color = if (isActive) DawnPalette.accent() else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.hy_browser_action_close_tab),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clickable {
                                            scope.launch {
                                                engine.tabs(
                                                    HyBrowserCommand.Tabs(
                                                        action = HyBrowserCommand.Tabs.TabAction.Close,
                                                        tabId = tab.tabId,
                                                    ),
                                                )
                                            }
                                        },
                                )
                            }
                        }
                    }
                    Surface(
                        color = DawnPalette.cardBg(),
                        shape = RoundedCornerShape(DawnCorners.chip),
                        border = BorderStroke(0.75.dp, DawnPalette.hairline()),
                        modifier = Modifier.clickable {
                            scope.launch {
                                engine.open(
                                    HyBrowserCommand.Open(
                                        url = "about:blank",
                                        mode = HyBrowserMode.Headed,
                                    ),
                                )
                            }
                        },
                    ) {
                        Box(
                            modifier = Modifier.padding(6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = stringResource(R.string.hy_browser_action_new_tab),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(8.dp))
            }

            if (activeTab?.isLoading == true) {
                LinearProgressIndicator(
                    color = DawnPalette.accent(),
                    trackColor = DawnPalette.trackBg(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                )
            }

            DawnInlineErrorBanner(
                message = inlineError,
                onDismiss = { inlineError = null },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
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
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(DawnCorners.banner))
                        .background(DawnPalette.warningSoft())
                        .border(0.75.dp, DawnPalette.warning().copy(alpha = 0.45f), RoundedCornerShape(DawnCorners.banner))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                        color = MaterialTheme.colorScheme.onSurface,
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

            // Main WebView viewport or headless status card.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(DawnCorners.card))
                    .background(DawnPalette.cardBg())
                    .border(0.75.dp, DawnPalette.hairline(), RoundedCornerShape(DawnCorners.card)),
            ) {
                if (activeTab == null || activeTab.mode == HyBrowserMode.Headless) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VisibilityOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = stringResource(R.string.hy_browser_headless_title),
                            style = DawnTextStyles.dialogTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.hy_browser_headless_subtitle),
                            style = DawnTextStyles.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (activeTab != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            DawnActionButton(
                                text = stringResource(R.string.hy_browser_mode_headed),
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
}
