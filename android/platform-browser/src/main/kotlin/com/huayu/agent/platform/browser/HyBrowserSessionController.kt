package com.huayu.agent.platform.browser

import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thread-safe lifecycle coordinator unifying [HyBrowserRouter], [HyWebViewEngine],
 * and optional [HyCdpBridgeAdapter].
 *
 * Security invariants:
 * - Cookie syncing via [syncSiteCookies] stays strictly in memory and returns only non-secret counts.
 * - All thrown errors are sanitized before leaving the controller (no cookies, tokens, or raw stacks).
 * - Anti-bot, login, 2FA, and CAPTCHA detections emit [HyNeedsYouReason] callbacks and never bypass gates.
 */
class HyBrowserSessionController private constructor(
    val webViewEngine: HyWebViewEngine?,
    val cdpAdapter: HyCdpBridgeAdapter?,
    private val cookieSyncHandler: (suspend (origin: String, targetId: String?) -> CookieSyncSummary)?,
    routerFactory: (HyBrowserNeedsYouCallback) -> HyBrowserRouter,
) {
    private val operationMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val needsYouCallbacks = CopyOnWriteArraySet<HyBrowserNeedsYouCallback>()
    private val lastEmittedKey = AtomicReference<NeedsYouDedupKey?>(null)

    private val _lastNeedsYouReason = MutableStateFlow<HyNeedsYouReason?>(null)
    val lastNeedsYouReason: StateFlow<HyNeedsYouReason?> = _lastNeedsYouReason.asStateFlow()

    private val internalNeedsYouDispatcher = HyBrowserNeedsYouCallback { event ->
        dispatchNeedsYou(event)
    }

    val router: HyBrowserRouter = routerFactory(internalNeedsYouDispatcher)

    val tabsState: StateFlow<List<HyTabInfo>>
        get() = router.tabsState

    val activeNeedsYou: StateFlow<HyNeedsYouEvent?>
        get() = router.activeNeedsYou

    val activeBackend: HyBrowserBackendKind
        get() = router.backendKind

    val isClosed: Boolean
        get() = closed.get()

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
        webViewEngine = webViewEngine,
        cdpAdapter = cdpAdapter,
        cookieSyncHandler = cdpAdapter?.let { adapter ->
            { origin, targetId -> adapter.syncSiteCookies(origin, targetId) }
        },
        routerFactory = { dispatcher ->
            HyBrowserRouter(
                webViewEngine = webViewEngine,
                cdpAdapter = cdpAdapter,
                accessibilityObserver = accessibilityObserver,
                initialBackend = initialBackend,
                autoFallbackEnabled = autoFallbackEnabled,
                allowEvalJs = allowEvalJs,
                needsYouCallback = dispatcher,
                accessibilityRootProvider = accessibilityRootProvider,
            )
        },
    ) {
        if (needsYouCallback != null) {
            needsYouCallbacks.add(needsYouCallback)
        }
    }

    internal constructor(
        webViewPort: HyBrowserPort,
        cdpPort: HyBrowserPort? = null,
        cdpAdapter: HyCdpBridgeAdapter? = null,
        accessibilityObserver: HyAccessibilityObserver = HyAccessibilityObserver(),
        initialBackend: HyBrowserBackendKind = HyBrowserBackendKind.WebView,
        autoFallbackEnabled: Boolean = true,
        allowEvalJs: Boolean = false,
        needsYouCallback: HyBrowserNeedsYouCallback? = null,
        accessibilityFallbackSource: HyAccessibilityFallbackSource? = null,
        cookieSyncHandler: (suspend (origin: String, targetId: String?) -> CookieSyncSummary)? = null,
    ) : this(
        webViewEngine = webViewPort as? HyWebViewEngine,
        cdpAdapter = cdpAdapter ?: (cdpPort as? HyCdpBridgeAdapter),
        cookieSyncHandler = cookieSyncHandler ?: (cdpAdapter ?: (cdpPort as? HyCdpBridgeAdapter))?.let { adapter ->
            { origin, targetId -> adapter.syncSiteCookies(origin, targetId) }
        },
        routerFactory = { dispatcher ->
            HyBrowserRouter(
                webViewPort = webViewPort,
                cdpPort = cdpPort,
                accessibilityObserver = accessibilityObserver,
                initialBackend = initialBackend,
                autoFallbackEnabled = autoFallbackEnabled,
                allowEvalJs = allowEvalJs,
                needsYouCallback = dispatcher,
                accessibilityFallbackSource = accessibilityFallbackSource,
            )
        },
    ) {
        if (needsYouCallback != null) {
            needsYouCallbacks.add(needsYouCallback)
        }
    }

    fun addNeedsYouCallback(callback: HyBrowserNeedsYouCallback) {
        if (!closed.get()) {
            needsYouCallbacks.add(callback)
        }
    }

    fun removeNeedsYouCallback(callback: HyBrowserNeedsYouCallback) {
        needsYouCallbacks.remove(callback)
    }

    fun selectBackend(kind: HyBrowserBackendKind): Boolean {
        if (closed.get()) return false
        return router.selectBackend(kind)
    }

    fun clearNeedsYou(tabId: String? = null) {
        router.clearNeedsYou(tabId)
        _lastNeedsYouReason.value = router.activeNeedsYou.value?.reason
        if (tabId == null || lastEmittedKey.get()?.tabId == tabId) {
            lastEmittedKey.set(null)
        }
    }

    fun clearSessionCookies() {
        if (closed.get()) return
        runCatching { webViewEngine?.cookiePool?.clearSessionCookies() }
    }

    suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> =
        executeGuarded { router.open(command) }

    suspend fun open(
        url: String,
        tabId: String? = null,
        mode: HyBrowserMode = HyBrowserMode.Headless,
        activate: Boolean = true,
    ): HyBrowserActionResult<HyTabInfo> =
        open(HyBrowserCommand.Open(url = url, tabId = tabId, mode = mode, activate = activate))

    suspend fun tabs(
        command: HyBrowserCommand.Tabs = HyBrowserCommand.Tabs(),
    ): HyBrowserActionResult<List<HyTabInfo>> =
        executeGuarded { router.tabs(command) }

    suspend fun tabs(
        action: HyBrowserCommand.Tabs.TabAction,
        tabId: String? = null,
    ): HyBrowserActionResult<List<HyTabInfo>> =
        tabs(HyBrowserCommand.Tabs(action = action, tabId = tabId))

    suspend fun snapshot(
        command: HyBrowserCommand.Snapshot = HyBrowserCommand.Snapshot(),
    ): HyBrowserActionResult<HyObservationSnapshot> =
        executeGuarded { router.snapshot(command) }

    suspend fun snapshot(
        tabId: String? = null,
        mode: HyObservationMode = HyObservationMode.Interactive,
        budget: HyObservationBudget = HyObservationBudget(),
        selector: String? = null,
    ): HyBrowserActionResult<HyObservationSnapshot> =
        snapshot(HyBrowserCommand.Snapshot(tabId = tabId, mode = mode, budget = budget, selector = selector))

    suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> =
        executeGuarded { router.click(command) }

    suspend fun click(
        ref: String? = null,
        selector: String? = null,
        tabId: String? = null,
    ): HyBrowserActionResult<String> =
        click(HyBrowserCommand.Click(tabId = tabId, ref = ref, selector = selector))

    suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
        executeGuarded { router.type(command) }

    suspend fun type(
        text: String,
        ref: String? = null,
        selector: String? = null,
        tabId: String? = null,
        clearFirst: Boolean = true,
        submit: Boolean = false,
    ): HyBrowserActionResult<String> =
        type(
            HyBrowserCommand.Type(
                tabId = tabId,
                ref = ref,
                selector = selector,
                text = text,
                clearFirst = clearFirst,
                submit = submit,
            ),
        )

    suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
        executeGuarded { router.scroll(command) }

    suspend fun scroll(
        direction: HyScrollDirection = HyScrollDirection.Down,
        amountPx: Int = 600,
        ref: String? = null,
        selector: String? = null,
        tabId: String? = null,
    ): HyBrowserActionResult<String> =
        scroll(
            HyBrowserCommand.Scroll(
                tabId = tabId,
                direction = direction,
                amountPx = amountPx,
                ref = ref,
                selector = selector,
            ),
        )

    suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        executeGuarded { router.waitFor(command) }

    suspend fun waitFor(
        condition: HyWaitCondition,
        tabId: String? = null,
    ): HyBrowserActionResult<String> =
        waitFor(HyBrowserCommand.WaitFor(tabId = tabId, condition = condition))

    suspend fun extractArticle(
        command: HyBrowserCommand.ExtractArticle = HyBrowserCommand.ExtractArticle(),
    ): HyBrowserActionResult<HyArticleSnapshot> =
        executeGuarded { router.extractArticle(command) }

    suspend fun extractArticle(
        tabId: String? = null,
        maxChars: Int = HyObservationBudget.DEFAULT_MAX_CHARS_READABLE,
    ): HyBrowserActionResult<HyArticleSnapshot> =
        extractArticle(HyBrowserCommand.ExtractArticle(tabId = tabId, maxChars = maxChars))

    /**
     * Synchronizes site-scoped cookies strictly in memory from the active CDP adapter into
     * the shared WebView cookie pool. Returns only non-secret counts and redacted error codes.
     */
    suspend fun syncSiteCookies(origin: String, targetId: String? = null): CookieSyncSummary {
        val normalizedOrigin = HyBrowserCookiePool.normalizeOrigin(origin)
            ?: return CookieSyncSummary(
                origin = "",
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = ERR_INVALID_ORIGIN,
            )
        if (closed.get()) {
            return CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = ERR_SESSION_CLOSED,
            )
        }
        val handler = cookieSyncHandler
            ?: return CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = ERR_CDP_UNAVAILABLE,
            )
        return operationMutex.withLock {
            if (closed.get()) {
                return@withLock CookieSyncSummary(
                    origin = normalizedOrigin,
                    syncedCount = 0,
                    skippedCount = 0,
                    ok = false,
                    errorCode = ERR_SESSION_CLOSED,
                )
            }
            try {
                handler(normalizedOrigin, targetId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                CookieSyncSummary(
                    origin = normalizedOrigin,
                    syncedCount = 0,
                    skippedCount = 0,
                    ok = false,
                    errorCode = ERR_COOKIE_SYNC_FAILED,
                )
            }
        }
    }

    /**
     * Dispatches a serialized `browser.*` `core-rpc` request under session lock.
     */
    suspend fun dispatchRpcJson(method: String, paramsJson: String): String =
        operationMutex.withLock {
            if (closed.get()) {
                HyBrowserJsonCodec.encodeResult(
                    HyBrowserActionResult.failure<Unit>(
                        backend = router.backendKind,
                        problem = HyBrowserErrors.unavailable("Browser session controller is closed"),
                    ),
                )
            } else {
                router.dispatchRpcJson(method, paramsJson)
            }
        }

    /**
     * Idempotently shuts down all active browser engines and clears registered callbacks.
     */
    suspend fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        operationMutex.withLock {
            try {
                runCatching { router.shutdown() }
            } finally {
                needsYouCallbacks.clear()
                lastEmittedKey.set(null)
                _lastNeedsYouReason.value = null
            }
        }
    }

    private suspend fun <T> executeGuarded(
        block: suspend () -> HyBrowserActionResult<T>,
    ): HyBrowserActionResult<T> {
        if (closed.get()) {
            return HyBrowserActionResult.failure(
                router.backendKind,
                HyBrowserErrors.unavailable("Browser session controller is closed"),
            )
        }
        return operationMutex.withLock {
            if (closed.get()) {
                return@withLock HyBrowserActionResult.failure(
                    router.backendKind,
                    HyBrowserErrors.unavailable("Browser session controller is closed"),
                )
            }
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                val safeDetail = HyBrowserErrors.sanitizeMessage(
                    err.message ?: err.javaClass.simpleName ?: "Browser session error",
                )
                HyBrowserActionResult.failure(
                    router.backendKind,
                    HyBrowserErrors.internal(safeDetail),
                )
            }
        }
    }

    private fun dispatchNeedsYou(event: HyNeedsYouEvent) {
        val key = NeedsYouDedupKey(event.tabId, event.reason, event.detectedAtMs)
        if (lastEmittedKey.getAndSet(key) == key) return
        _lastNeedsYouReason.value = event.reason
        for (callback in needsYouCallbacks) {
            runCatching { callback.onNeedsYou(event) }
        }
    }

    private data class NeedsYouDedupKey(
        val tabId: String,
        val reason: HyNeedsYouReason,
        val detectedAtMs: Long,
    )

    companion object {
        const val ERR_INVALID_ORIGIN: String = "INVALID_ORIGIN"
        const val ERR_SESSION_CLOSED: String = "SESSION_CLOSED"
        const val ERR_CDP_UNAVAILABLE: String = "CDP_UNAVAILABLE"
        const val ERR_COOKIE_SYNC_FAILED: String = "COOKIE_SYNC_FAILED"
    }
}
