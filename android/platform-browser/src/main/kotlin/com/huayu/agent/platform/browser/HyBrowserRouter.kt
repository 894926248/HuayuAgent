package com.huayu.agent.platform.browser

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Snapshot container supplying a foreground [AccessibilityNodeInfo] root to [HyBrowserRouter].
 */
data class HyAccessibilityRootSnapshot(
    val root: AccessibilityNodeInfo?,
    val isForeground: Boolean,
    val windowLabel: String? = null,
    val recycleRoot: Boolean = false,
)

/**
 * Pluggable Tier 3 observation fallback contract (defaults to [HyAccessibilityObserver]).
 */
fun interface HyAccessibilityFallbackSource {
    fun observe(
        mode: HyObservationMode,
        budget: HyObservationBudget,
    ): HyBrowserActionResult<HyObservationSnapshot>
}

/**
 * Unified 3-tier `HyBrowser` router selecting and automatically falling back across:
 * 1. Primary built-in [HyWebViewEngine] (0 MB incremental, headed + headless dual-mode)
 * 2. Optional Tier 2 [HyCdpBridgeAdapter] (Chrome CDP forwarded via `Hyzuku`)
 * 3. Tier 3 [HyAccessibilityObserver] (foreground-only `AccessibilityNodeInfo` fallback)
 *
 * When any tier detects login, 2FA, or CAPTCHA / human verification, the router NEVER falls back
 * to another backend to bypass the gate — instead it immediately records and emits a structured
 * [HyNeedsYouEvent] (`LoginRequired`, `TwoFactorRequired`, `CaptchaDetected`, or
 * `HumanVerificationRequired`) for user takeover.
 *
 * Also exposes [dispatchRpcJson] for `core-rpc` / `debug-api` integration across all 12 methods.
 */
class HyBrowserRouter private constructor(
    private val primaryWebViewPort: HyBrowserPort,
    val webViewEngine: HyWebViewEngine?,
    val cdpAdapter: HyCdpBridgeAdapter?,
    private val cdpPort: HyBrowserPort?,
    val accessibilityObserver: HyAccessibilityObserver,
    initialBackend: HyBrowserBackendKind,
    private val autoFallbackEnabled: Boolean,
    private val allowEvalJs: Boolean,
    private val needsYouCallback: HyBrowserNeedsYouCallback?,
    private val accessibilityFallbackSource: HyAccessibilityFallbackSource?,
) : HyBrowserPort {

    constructor(
        webViewEngine: HyWebViewEngine,
        cdpAdapter: HyCdpBridgeAdapter? = null,
        accessibilityObserver: HyAccessibilityObserver = HyAccessibilityObserver(),
        initialBackend: HyBrowserBackendKind = HyBrowserBackendKind.WebView,
        autoFallbackEnabled: Boolean = true,
        allowEvalJs: Boolean = false,
        needsYouCallback: HyBrowserNeedsYouCallback? = null,
        accessibilityRootProvider: (() -> HyAccessibilityRootSnapshot)? = null,
    ) : this(
        primaryWebViewPort = webViewEngine,
        webViewEngine = webViewEngine,
        cdpAdapter = cdpAdapter,
        cdpPort = cdpAdapter,
        accessibilityObserver = accessibilityObserver,
        initialBackend = initialBackend,
        autoFallbackEnabled = autoFallbackEnabled,
        allowEvalJs = allowEvalJs,
        needsYouCallback = needsYouCallback,
        accessibilityFallbackSource = accessibilityRootProvider?.let { provider ->
            HyAccessibilityFallbackSource { mode, budget ->
                val snap = provider()
                accessibilityObserver.observeForeground(
                    root = snap.root,
                    isForeground = snap.isForeground,
                    windowLabel = snap.windowLabel,
                    mode = mode,
                    budget = budget,
                    recycleRoot = snap.recycleRoot,
                )
            }
        },
    )

    internal constructor(
        webViewPort: HyBrowserPort,
        cdpPort: HyBrowserPort? = null,
        accessibilityObserver: HyAccessibilityObserver = HyAccessibilityObserver(),
        initialBackend: HyBrowserBackendKind = HyBrowserBackendKind.WebView,
        autoFallbackEnabled: Boolean = true,
        allowEvalJs: Boolean = false,
        needsYouCallback: HyBrowserNeedsYouCallback? = null,
        accessibilityFallbackSource: HyAccessibilityFallbackSource? = null,
    ) : this(
        primaryWebViewPort = webViewPort,
        webViewEngine = webViewPort as? HyWebViewEngine,
        cdpAdapter = cdpPort as? HyCdpBridgeAdapter,
        cdpPort = cdpPort,
        accessibilityObserver = accessibilityObserver,
        initialBackend = initialBackend,
        autoFallbackEnabled = autoFallbackEnabled,
        allowEvalJs = allowEvalJs,
        needsYouCallback = needsYouCallback,
        accessibilityFallbackSource = accessibilityFallbackSource,
    )

    @Volatile
    private var activeBackend: HyBrowserBackendKind = initialBackend

    private val _activeNeedsYou = MutableStateFlow<HyNeedsYouEvent?>(null)
    val activeNeedsYou: StateFlow<HyNeedsYouEvent?> = _activeNeedsYou.asStateFlow()

    override val backendKind: HyBrowserBackendKind
        get() = activeBackend

    override val tabsState: StateFlow<List<HyTabInfo>>
        get() = when (activeBackend) {
            HyBrowserBackendKind.ChromeCdp -> cdpPort?.tabsState ?: primaryWebViewPort.tabsState
            else -> primaryWebViewPort.tabsState
        }

    fun selectBackend(kind: HyBrowserBackendKind): Boolean {
        if (kind == HyBrowserBackendKind.ChromeCdp && cdpPort == null) return false
        activeBackend = kind
        return true
    }

    fun clearNeedsYou(tabId: String? = null) {
        val current = _activeNeedsYou.value
        if (tabId == null || current?.tabId == tabId) {
            _activeNeedsYou.value = null
        }
        if (tabId != null) {
            webViewEngine?.resumeFromNeedsYou(tabId)
        }
    }

    private fun activePort(): HyBrowserPort = when (activeBackend) {
        HyBrowserBackendKind.ChromeCdp -> cdpPort ?: primaryWebViewPort
        else -> primaryWebViewPort
    }

    private fun isBackendUnavailable(result: HyBrowserActionResult<*>): Boolean =
        !result.ok &&
            result.needsYou == null &&
            (result.problem?.status == 503 || result.problem?.code == "BRIDGE_UNAVAILABLE")

    private fun emitNeedsYou(event: HyNeedsYouEvent) {
        _activeNeedsYou.value = event
        needsYouCallback?.onNeedsYou(event)
    }

    private fun <T> observeNeedsYou(result: HyBrowserActionResult<T>): HyBrowserActionResult<T> {
        result.needsYou?.let { event ->
            emitNeedsYou(event)
            return result
        }
        val snap = result.value as? HyObservationSnapshot
        val reason = snap?.needsYouReason
        if (snap != null && reason != null) {
            val event = HyNeedsYouEvent(
                tabId = snap.tabId,
                url = snap.url,
                title = snap.title,
                reason = reason,
                indicator = snap.needsYouIndicator ?: reason.wireName,
                promotedToHeaded = true,
                detectedAtMs = System.currentTimeMillis(),
            )
            emitNeedsYou(event)
            return result.copy(needsYou = event)
        }
        return result
    }

    private suspend fun <T> routeWithFallback(
        call: suspend (HyBrowserPort) -> HyBrowserActionResult<T>,
    ): HyBrowserActionResult<T> {
        val primary = activePort()
        val firstResult = observeNeedsYou(call(primary))
        if (firstResult.ok || !autoFallbackEnabled || !isBackendUnavailable(firstResult)) {
            return firstResult
        }
        if (primary.backendKind == HyBrowserBackendKind.WebView && cdpPort != null) {
            val cdpResult = observeNeedsYou(call(cdpPort))
            if (cdpResult.ok || !isBackendUnavailable(cdpResult)) {
                return cdpResult
            }
            return cdpResult
        }
        return firstResult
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
    ): HyBrowserActionResult<HyObservationSnapshot> = observeNeedsYou(
        accessibilityObserver.observeForeground(
            root = root,
            isForeground = isForeground,
            windowLabel = windowLabel,
            mode = mode,
            budget = budget,
            recycleRoot = recycleRoot,
        ),
    )

    /**
     * Dispatches any `browser.*` `core-rpc` JSON request through the 3-tier router.
     */
    suspend fun dispatchRpcJson(method: String, paramsJson: String): String =
        HyBrowserJsonCodec.dispatchRaw(this, method, paramsJson, allowEvalJs = allowEvalJs)

    override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> =
        routeWithFallback { it.open(command) }

    override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> =
        routeWithFallback { it.tabs(command) }

    override suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot> {
        val directFallback = activeBackend == HyBrowserBackendKind.AccessibilityFallback
        if (directFallback) {
            return accessibilityFallbackSource?.observe(command.mode, command.budget)?.let(::observeNeedsYou)
                ?: HyBrowserActionResult.failure(
                    HyBrowserBackendKind.AccessibilityFallback,
                    HyBrowserErrors.unavailable("Accessibility fallback provider not configured"),
                )
        }
        val primaryOrCdp = routeWithFallback { it.snapshot(command) }
        if (primaryOrCdp.ok || !autoFallbackEnabled || !isBackendUnavailable(primaryOrCdp)) {
            return primaryOrCdp
        }
        val fallback = accessibilityFallbackSource?.observe(command.mode, command.budget)?.let(::observeNeedsYou)
        return fallback ?: primaryOrCdp
    }

    override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> =
        routeWithFallback { it.click(command) }

    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
        routeWithFallback { it.type(command) }

    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> =
        routeWithFallback { it.press(command) }

    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> =
        routeWithFallback { it.select(command) }

    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
        routeWithFallback { it.scroll(command) }

    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        routeWithFallback { it.waitFor(command) }

    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> =
        routeWithFallback { it.evalJs(command) }

    override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> =
        routeWithFallback { it.screenshot(command) }

    override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> =
        routeWithFallback { it.extractArticle(command) }

    override suspend fun shutdown() {
        cdpPort?.shutdown()
        primaryWebViewPort.shutdown()
    }
}
