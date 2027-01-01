package com.huayu.agent.platform.browser

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.StateFlow

/**
 * Unified 3-tier `HyBrowser` router selecting between:
 * 1. Primary built-in [HyWebViewEngine] (0 MB incremental, headed + headless dual-mode)
 * 2. Optional Tier 2 [HyCdpBridgeAdapter] (Chrome CDP forwarded via `Hyzuku`)
 * 3. Tier 3 [HyAccessibilityObserver] (foreground-only `AccessibilityNodeInfo` fallback)
 *
 * Also exposes [dispatchRpcJson] for `core-rpc` / `debug-api` integration across all 12 methods.
 */
class HyBrowserRouter(
    val webViewEngine: HyWebViewEngine,
    val cdpAdapter: HyCdpBridgeAdapter? = null,
    val accessibilityObserver: HyAccessibilityObserver = HyAccessibilityObserver(),
    initialBackend: HyBrowserBackendKind = HyBrowserBackendKind.WebView,
) : HyBrowserPort {

    @Volatile
    private var activeBackend: HyBrowserBackendKind = initialBackend

    override val backendKind: HyBrowserBackendKind
        get() = activeBackend

    override val tabsState: StateFlow<List<HyTabInfo>>
        get() = when (activeBackend) {
            HyBrowserBackendKind.ChromeCdp -> cdpAdapter?.tabsState ?: webViewEngine.tabsState
            else -> webViewEngine.tabsState
        }

    fun selectBackend(kind: HyBrowserBackendKind): Boolean {
        if (kind == HyBrowserBackendKind.ChromeCdp && cdpAdapter == null) return false
        activeBackend = kind
        return true
    }

    private fun activePort(): HyBrowserPort = when (activeBackend) {
        HyBrowserBackendKind.ChromeCdp -> cdpAdapter ?: webViewEngine
        else -> webViewEngine
    }

    /**
     * Foreground-only accessibility fallback snapshot sharing the exact same `ROLE_ALIAS` output.
     */
    fun observeForegroundAccessibility(
        root: AccessibilityNodeInfo?,
        isForeground: Boolean,
        windowLabel: String? = null,
        mode: HyObservationMode = HyObservationMode.Interactive,
        budget: HyObservationBudget = HyObservationBudget(),
        recycleRoot: Boolean = false,
    ): HyBrowserActionResult<HyObservationSnapshot> = accessibilityObserver.observeForeground(
        root = root,
        isForeground = isForeground,
        windowLabel = windowLabel,
        mode = mode,
        budget = budget,
        recycleRoot = recycleRoot,
    )

    /**
     * Dispatches any `browser.*` `core-rpc` JSON request to the currently selected tier.
     */
    suspend fun dispatchRpcJson(method: String, paramsJson: String): String =
        HyBrowserJsonCodec.dispatchRaw(activePort(), method, paramsJson)

    override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> =
        activePort().open(command)

    override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> =
        activePort().tabs(command)

    override suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot> =
        activePort().snapshot(command)

    override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> =
        activePort().click(command)

    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
        activePort().type(command)

    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> =
        activePort().press(command)

    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> =
        activePort().select(command)

    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
        activePort().scroll(command)

    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        activePort().waitFor(command)

    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> =
        activePort().evalJs(command)

    override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> =
        activePort().screenshot(command)

    override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> =
        activePort().extractArticle(command)

    override suspend fun shutdown() {
        cdpAdapter?.shutdown()
        webViewEngine.shutdown()
    }
}
