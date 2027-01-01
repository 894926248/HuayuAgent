package com.huayu.agent.platform.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayOutputStream
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Primary Tier 1 `HyBrowser` engine reusing Android's system `WebView` (0 MB extra binary).
 *
 * Supports dual-mode tabs sharing [cookiePool]:
 * - [HyBrowserMode.Headless]: off-screen laid-out `WebView` ready for snapshots, actions, and screenshots.
 * - [HyBrowserMode.Headed]: the exact same `WebView` instance reparented into [HyBrowserPanel]
 *   with zero reload or session loss.
 *
 * When a login form, 2FA prompt, or human verification challenge is detected, the engine
 * automatically promotes the tab to [HyBrowserMode.Headed] and notifies [needsYouCallback].
 * Automated actions never attempt to solve or bypass challenges.
 */
class HyWebViewEngine(
    private val context: Context,
    val cookiePool: HyBrowserCookiePool = HyBrowserCookiePool(),
    private val needsYouCallback: HyBrowserNeedsYouCallback? = null,
    private val maxTabs: Int = DEFAULT_MAX_TABS,
    private val headlessWidthPx: Int = DEFAULT_HEADLESS_WIDTH_PX,
    private val headlessHeightPx: Int = DEFAULT_HEADLESS_HEIGHT_PX,
    private val allowEvalJs: Boolean = false,
    private val loadTimeoutMs: Long = DEFAULT_LOAD_TIMEOUT_MS,
    private val actionTimeoutMs: Long = DEFAULT_EVAL_TIMEOUT_MS,
) : HyBrowserPort {
    override val backendKind: HyBrowserBackendKind = HyBrowserBackendKind.WebView

    private val clampedLoadTimeoutMs = loadTimeoutMs.coerceIn(1_000L, 60_000L)
    private val clampedActionTimeoutMs = actionTimeoutMs.coerceIn(250L, 30_000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tabCounter = AtomicInteger(1)
    private val tabs = LinkedHashMap<String, TabRecord>()
    private var activeTabId: String? = null

    private val _tabsState = MutableStateFlow<List<HyTabInfo>>(emptyList())
    override val tabsState: StateFlow<List<HyTabInfo>> = _tabsState.asStateFlow()

    private val _activeNeedsYou = MutableStateFlow<HyNeedsYouEvent?>(null)
    val activeNeedsYou: StateFlow<HyNeedsYouEvent?> = _activeNeedsYou.asStateFlow()

    private data class TabRecord(
        val tabId: String,
        val webView: WebView,
        val bridge: HyBrowserJsBridge,
        val stableRefs: StableRefRegistry,
        var mode: HyBrowserMode,
        var title: String = "",
        var url: String = "about:blank",
        var isLoading: Boolean = false,
        var canGoBack: Boolean = false,
        var canGoForward: Boolean = false,
        var needsYouReason: HyNeedsYouReason? = null,
        var pendingPageLoad: CompletableDeferred<Unit>? = null,
        var destroyed: Boolean = false,
    )

    private fun publishStateLocked() {
        val activeId = activeTabId
        _tabsState.value = tabs.values.map { rec ->
            HyTabInfo(
                tabId = rec.tabId,
                title = rec.title,
                url = rec.url,
                mode = rec.mode,
                backend = HyBrowserBackendKind.WebView,
                isActive = rec.tabId == activeId,
                isLoading = rec.isLoading,
                canGoBack = rec.canGoBack,
                canGoForward = rec.canGoForward,
                needsYouReason = rec.needsYouReason,
            )
        }
    }

    /**
     * Returns the live [WebView] instance for [tabId] so [HyBrowserPanel] can attach it cleanly.
     * Detaches from any previous parent container other than [targetParent] to avoid redundant
     * detach/re-attach churn and `IllegalStateException`.
     */
    fun acquireWebViewForHost(tabId: String, targetParent: ViewGroup? = null): WebView? {
        val record = synchronized(tabs) { tabs[tabId]?.takeUnless { it.destroyed } } ?: return null
        val parent = record.webView.parent as? ViewGroup
        if (parent != null && parent !== targetParent) parent.removeView(record.webView)
        return record.webView
    }

    /**
     * Switches a tab between [HyBrowserMode.Headed] and [HyBrowserMode.Headless] without reloading.
     * Preserves live DOM, scroll offset, `stableRefs`, and shared [cookiePool] session state.
     */
    fun setTabMode(tabId: String, mode: HyBrowserMode): Boolean {
        val record = synchronized(tabs) {
            val rec = tabs[tabId]?.takeUnless { it.destroyed } ?: return false
            if (rec.mode == mode) return true
            rec.mode = mode
            publishStateLocked()
            rec
        }
        if (mode == HyBrowserMode.Headless) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ensureOffscreenLayout(record.webView)
            } else {
                record.webView.post {
                    if (!record.destroyed) ensureOffscreenLayout(record.webView)
                }
            }
        }
        return true
    }

    /**
     * Clears the pending `Needs you` takeover flag after the user finishes manual verification.
     */
    fun resumeFromNeedsYou(tabId: String) {
        synchronized(tabs) {
            tabs[tabId]?.needsYouReason = null
            if (_activeNeedsYou.value?.tabId == tabId) {
                _activeNeedsYou.value = null
            }
            publishStateLocked()
        }
    }

    fun goBack(tabId: String) {
        val rec = synchronized(tabs) { tabs[tabId] } ?: return
        rec.webView.post { if (rec.webView.canGoBack()) rec.webView.goBack() }
    }

    fun goForward(tabId: String) {
        val rec = synchronized(tabs) { tabs[tabId] } ?: return
        rec.webView.post { if (rec.webView.canGoForward()) rec.webView.goForward() }
    }

    fun reload(tabId: String) {
        val rec = synchronized(tabs) { tabs[tabId] } ?: return
        rec.webView.post { rec.webView.reload() }
    }

    override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> {
        val url = command.url.trim().ifEmpty { "about:blank" }
        if (!HyBrowserCookiePool.isAllowedNavigationUrl(url)) {
            return HyBrowserActionResult.failure(
                backend = backendKind,
                problem = HyBrowserErrors.permissionDenied("Blocked disallowed URL scheme"),
            )
        }

        val record = withContext(Dispatchers.Main.immediate) {
            synchronized(tabs) {
                val existing = command.tabId?.let { tabs[it] }
                if (existing != null) {
                    existing.mode = command.mode
                    if (command.activate) activeTabId = existing.tabId
                    existing
                } else {
                    if (tabs.size >= maxTabs) {
                        val oldestKey = tabs.keys.firstOrNull { it != activeTabId } ?: tabs.keys.firstOrNull()
                        if (oldestKey != null) destroyTabLocked(oldestKey)
                    }
                    createTabLocked(command.tabId, command.mode, command.activate)
                }
            }
        }

        val loadSignal = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main.immediate) {
            record.pendingPageLoad = loadSignal
            record.url = url
            record.isLoading = url != "about:blank"
            record.needsYouReason = null
            record.stableRefs.clear()
            ensureOffscreenLayout(record.webView)
            synchronized(tabs) { publishStateLocked() }
            record.webView.loadUrl(url)
            if (url == "about:blank") loadSignal.complete(Unit)
        }

        try {
            withTimeoutOrNull(clampedLoadTimeoutMs) { loadSignal.await() }
        } finally {
            if (record.pendingPageLoad === loadSignal) {
                record.pendingPageLoad = null
            }
        }
        withContext(Dispatchers.Main.immediate) {
            if (!record.destroyed) {
                installObservationScript(record)
                record.canGoBack = record.webView.canGoBack()
                record.canGoForward = record.webView.canGoForward()
                record.url = record.webView.url ?: record.url
                record.title = record.webView.title.orEmpty()
                record.isLoading = false
                synchronized(tabs) { publishStateLocked() }
            }
        }

        val info = snapshotTabInfo(record.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("Tab disposed"))
        return HyBrowserActionResult.success(backendKind, info, summary = "Opened ${info.url}")
    }

    override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> {
        val failure = withContext(Dispatchers.Main.immediate) {
            synchronized(tabs) {
                when (command.action) {
                    HyBrowserCommand.Tabs.TabAction.List -> Unit
                    HyBrowserCommand.Tabs.TabAction.Switch -> {
                        val target = command.tabId
                        if (target != null && tabs.containsKey(target)) {
                            activeTabId = target
                        } else {
                            return@withContext HyBrowserActionResult.failure<List<HyTabInfo>>(
                                backendKind,
                                HyBrowserErrors.notFound("Tab not found"),
                            )
                        }
                    }
                    HyBrowserCommand.Tabs.TabAction.Close -> {
                        val target = command.tabId ?: activeTabId
                        if (target != null && tabs.containsKey(target)) {
                            destroyTabLocked(target)
                            if (activeTabId == target) {
                                activeTabId = tabs.keys.lastOrNull()
                            }
                        } else {
                            return@withContext HyBrowserActionResult.failure<List<HyTabInfo>>(
                                backendKind,
                                HyBrowserErrors.notFound("Tab not found"),
                            )
                        }
                    }
                }
                publishStateLocked()
                null
            }
        }
        return failure ?: HyBrowserActionResult.success(backendKind, _tabsState.value)
    }

    override suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))

        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        val maxNodes = command.budget.clampedNodes()
        val raw = evaluateJsRaw(record.webView, HyObservationScript.snapshotCall(command.selector, maxNodes))
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Observation script returned null"))

        val payload = parseJsonResultObject(raw)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("Failed to parse observation snapshot"))

        val url = payload.optString("url", record.url)
        val title = payload.optString("title", record.title)
        val treesArr = payload.optJSONArray("trees") ?: JSONArray()
        val treeTruncated = payload.optBoolean("treeTruncated", false)
        val parsedTrees = HyObservationSpec.parseTreesJson(treesArr)
        val rendered = HyObservationRenderer.render(
            trees = parsedTrees,
            stableRefs = record.stableRefs,
            mode = command.mode,
            budget = command.budget,
        )

        val flags = LinkedHashSet<HyNeedsYouReason>()
        val jsFlagsArr = payload.optJSONArray("challengeFlags")
        if (jsFlagsArr != null) {
            for (i in 0 until jsFlagsArr.length()) {
                HyNeedsYouReason.fromWireName(jsFlagsArr.optString(i))?.let(flags::add)
            }
        }
        val gateObj = payload.optJSONObject("gate")
        val jsReason = gateObj?.let { HyNeedsYouReason.fromWireName(it.optString("reason")) }
        val jsIndicator = gateObj?.optString("indicator")?.takeIf { it.isNotBlank() }
        val kotlinDetection = HyChallengeDetector.detect(parsedTrees, url, title)
        kotlinDetection?.flags?.let(flags::addAll)

        val resolvedReason = jsReason ?: kotlinDetection?.primaryReason
        val resolvedIndicator = jsIndicator ?: kotlinDetection?.indicator
        val needsYouEvent = if (resolvedReason != null) {
            flags.add(resolvedReason)
            promoteToHeadedAndNotify(record, url, title, resolvedReason, resolvedIndicator.orEmpty())
        } else {
            null
        }

        return HyBrowserActionResult.success(
            backend = backendKind,
            value = HyObservationSnapshot(
                tabId = record.tabId,
                backend = backendKind,
                mode = command.mode,
                url = url,
                title = title,
                text = rendered.text,
                nodeCount = rendered.nodeCount,
                truncated = rendered.truncated || treeTruncated,
                refs = rendered.refs,
                needsYouReason = needsYouEvent?.reason ?: record.needsYouReason,
                needsYouIndicator = needsYouEvent?.indicator ?: resolvedIndicator,
                challengeFlags = flags,
            ),
            summary = "Observed ${rendered.nodeCount} nodes (${command.mode.wireName})",
        )
    }

    override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        guardHumanTakeover(record)?.let { return it }
        val nodeKey = when (val res = HyRefValidator.resolve(record.stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, res.problem)
            is HyRefValidator.Resolution.Resolved -> res.backendNodeId
        }
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        return runDomAction(record, HyObservationScript.clickCall(nodeKey, command.selector))
    }

    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        guardHumanTakeover(record)?.let { return it }
        if (command.text.length > HyBrowserJsBridge.MAX_TYPE_TEXT_CHARS) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.invalidArgument("type text exceeds max length"))
        }
        val nodeKey = when (val res = HyRefValidator.resolve(record.stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, res.problem)
            is HyRefValidator.Resolution.Resolved -> res.backendNodeId
        }
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        return runDomAction(
            record,
            HyObservationScript.typeCall(nodeKey, command.selector, command.text, command.clearFirst, command.submit),
        )
    }

    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        guardHumanTakeover(record)?.let { return it }
        if (command.key.isBlank() || command.key.length > HyBrowserJsBridge.MAX_KEY_NAME_CHARS) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.invalidArgument("Invalid key name"))
        }
        val nodeKey = when (val res = HyRefValidator.resolve(record.stableRefs, command.ref, command.selector, requireTarget = false)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, res.problem)
            is HyRefValidator.Resolution.Resolved -> res.backendNodeId
        }
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        return runDomAction(record, HyObservationScript.pressCall(nodeKey, command.selector, command.key.trim()))
    }

    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        guardHumanTakeover(record)?.let { return it }
        val nodeKey = when (val res = HyRefValidator.resolve(record.stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, res.problem)
            is HyRefValidator.Resolution.Resolved -> res.backendNodeId
        }
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        return runDomAction(record, HyObservationScript.selectCall(nodeKey, command.selector, command.value))
    }

    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        val nodeKey = when (val res = HyRefValidator.resolve(record.stableRefs, command.ref, command.selector, requireTarget = false)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, res.problem)
            is HyRefValidator.Resolution.Resolved -> res.backendNodeId
        }
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        return runDomAction(
            record,
            HyObservationScript.scrollCall(nodeKey, command.selector, command.direction, command.amountPx),
        )
    }

    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        guardHumanTakeover(record)?.let { return it }
        val condition = command.condition
        if (condition.selector.isNullOrBlank() && condition.text.isNullOrBlank() && condition.urlContains.isNullOrBlank()) {
            return HyBrowserActionResult.failure(
                backendKind,
                HyBrowserErrors.invalidArgument("wait_for requires selector, text, or urlContains"),
            )
        }
        val deadline = System.currentTimeMillis() + condition.clampedTimeoutMs
        val pollMs = condition.clampedPollMs
        while (System.currentTimeMillis() <= deadline) {
            currentCoroutineContext().ensureActive()
            if (record.destroyed) {
                return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("Tab disposed"))
            }
            withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
            val matchedRaw = evaluateJsRaw(record.webView, HyObservationScript.waitConditionCall(condition))
            val matched = decodeJsString(matchedRaw)?.equals("true", ignoreCase = true) == true
            if (matched) {
                return HyBrowserActionResult.success(backendKind, "matched", summary = "Wait condition satisfied")
            }
            val gateRaw = evaluateJsRaw(record.webView, HyObservationScript.detectGateCall())
            val gateObj = gateRaw?.let(::parseJsonResultObject)
            val gateReason = gateObj?.let { HyNeedsYouReason.fromWireName(it.optString("reason")) }
            if (gateReason != null) {
                val event = promoteToHeadedAndNotify(
                    record = record,
                    url = record.url,
                    title = record.title,
                    reason = gateReason,
                    indicator = gateObj.optString("indicator"),
                )
                return HyBrowserActionResult.failure(
                    backend = backendKind,
                    problem = HyBrowserErrors.needsYou(gateReason, "Paused for manual user takeover (${gateReason.wireName})"),
                    needsYou = event,
                )
            }
            delay(pollMs)
        }
        return HyBrowserActionResult.failure(
            backendKind,
            HyBrowserErrors.timedOut("wait_for condition timed out after ${condition.clampedTimeoutMs}ms"),
        )
    }

    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        val denied = HyEvalJsPolicy.validate(command.script, allowEvalJs)
        if (denied != null) {
            return HyBrowserActionResult.failure(backendKind, denied)
        }
        val raw = evaluateJsRaw(record.webView, command.script)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.timedOut("eval_js timed out"))
        val limit = command.maxResultChars.coerceIn(HyEvalJsPolicy.MIN_RESULT_CHARS, HyEvalJsPolicy.MAX_RESULT_CHARS)
        val redacted = HyBrowserErrors.sanitizeMessage(raw, maxLen = limit)
        return HyBrowserActionResult.success(backendKind, redacted)
    }

    override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        val maxW = command.maxWidth.coerceIn(128, 2160)
        val maxH = command.maxHeight.coerceIn(128, 3840)

        val pngResult = withContext(Dispatchers.Main.immediate) {
            val wv = record.webView
            ensureOffscreenLayout(wv)
            val srcW = wv.width.coerceAtLeast(1)
            val srcH = wv.height.coerceAtLeast(1)
            val scale = minOf(1f, maxW.toFloat() / srcW.toFloat(), maxH.toFloat() / srcH.toFloat())
            val targetW = (srcW * scale).toInt().coerceAtLeast(1)
            val targetH = (srcH * scale).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                wv.draw(canvas)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                Triple(targetW, targetH, out.toByteArray())
            } finally {
                bitmap.recycle()
            }
        }
        return HyBrowserActionResult.success(
            backendKind,
            HyScreenshotResult(
                tabId = record.tabId,
                width = pngResult.first,
                height = pngResult.second,
                pngBytes = pngResult.third,
            ),
        )
    }

    override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> {
        val record = resolveTab(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("No active browser tab"))
        withContext(Dispatchers.Main.immediate) { installObservationScript(record) }
        val limit = command.maxChars.coerceIn(
            HyObservationBudget.MIN_CHARS,
            HyObservationBudget.MAX_CHARS_READABLE,
        )
        val raw = evaluateJsRaw(record.webView, HyObservationScript.extractArticleCall(limit))
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Article extractor returned null"))
        val obj = parseJsonResultObject(raw)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("Failed to parse article output"))
        val content = obj.optString("content")
        return HyBrowserActionResult.success(
            backendKind,
            HyArticleSnapshot(
                tabId = record.tabId,
                url = obj.optString("url", record.url),
                title = obj.optString("title", record.title),
                byline = obj.optString("byline").takeIf { it.isNotBlank() && it != "null" },
                content = content,
                charCount = obj.optInt("charCount", content.length),
                truncated = obj.optBoolean("truncated", false),
            ),
        )
    }

    override suspend fun shutdown() {
        withContext(Dispatchers.Main.immediate) {
            synchronized(tabs) {
                val keys = tabs.keys.toList()
                for (key in keys) destroyTabLocked(key)
                activeTabId = null
                publishStateLocked()
            }
            cookiePool.flush()
        }
        scope.cancel()
    }

    private fun guardHumanTakeover(record: TabRecord): HyBrowserActionResult<String>? {
        val reason = record.needsYouReason ?: return null
        val event = HyNeedsYouEvent(
            tabId = record.tabId,
            url = record.url,
            title = record.title,
            reason = reason,
            indicator = "active_needs_you",
            promotedToHeaded = record.mode == HyBrowserMode.Headed,
            detectedAtMs = System.currentTimeMillis(),
        )
        return HyBrowserActionResult.failure(
            backend = backendKind,
            problem = HyBrowserErrors.needsYou(reason, "Paused for manual user takeover (${reason.wireName})"),
            needsYou = event,
        )
    }

    private suspend fun runDomAction(record: TabRecord, js: String): HyBrowserActionResult<String> {
        val raw = evaluateJsRaw(record.webView, js)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("DOM action returned null"))
        val obj = parseJsonResultObject(raw)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("Invalid DOM action response"))
        return if (obj.optBoolean("ok", false)) {
            HyBrowserActionResult.success(backendKind, obj.optString("detail", "ok"))
        } else {
            HyBrowserActionResult.failure(
                backendKind,
                HyBrowserErrors.notFound(obj.optString("error", "Element action failed")),
            )
        }
    }

    private fun resolveTab(requestedId: String?): TabRecord? = synchronized(tabs) {
        val key = requestedId?.takeIf { it.isNotBlank() } ?: activeTabId ?: return null
        tabs[key]?.takeUnless { it.destroyed }
    }

    private fun snapshotTabInfo(tabId: String): HyTabInfo? = synchronized(tabs) {
        _tabsState.value.firstOrNull { it.tabId == tabId }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTabLocked(requestedId: String?, mode: HyBrowserMode, activate: Boolean): TabRecord {
        val id = requestedId?.takeIf { it.isNotBlank() } ?: "tab-${tabCounter.getAndIncrement()}"
        val webView = WebView(context.applicationContext)
        configureSafeSettings(webView)
        cookiePool.attach(webView)

        val stableRefs = StableRefRegistry()
        val bridge = HyBrowserJsBridge(
            tabId = id,
            bridgeToken = HyBrowserJsBridge.generateToken(),
            portProvider = { this },
            dispatchScope = scope,
            onNeedsYouDetected = { tabId, url, title, reason, indicator ->
                val rec = synchronized(tabs) { tabs[tabId]?.takeUnless { it.destroyed } } ?: return@HyBrowserJsBridge
                promoteToHeadedAndNotify(rec, url, title, reason, indicator)
            },
            allowEvalJs = allowEvalJs,
        )
        webView.addJavascriptInterface(bridge, HyObservationScript.BRIDGE_NAME)

        val record = TabRecord(
            tabId = id,
            webView = webView,
            bridge = bridge,
            stableRefs = stableRefs,
            mode = mode,
        )

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                synchronized(tabs) {
                    record.title = title.orEmpty()
                    publishStateLocked()
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUri: Uri = request?.url ?: return true
                return !HyBrowserCookiePool.isAllowedNavigationUrl(targetUri.toString())
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                synchronized(tabs) {
                    record.url = url.orEmpty()
                    record.isLoading = true
                    record.needsYouReason = null
                    record.stableRefs.clear()
                    publishStateLocked()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                record.url = url.orEmpty()
                record.title = view?.title.orEmpty()
                record.isLoading = false
                record.canGoBack = view?.canGoBack() == true
                record.canGoForward = view?.canGoForward() == true
                record.bridge.rotateToken()
                installObservationScript(record)
                record.pendingPageLoad?.complete(Unit)
                synchronized(tabs) { publishStateLocked() }
            }
        }

        ensureOffscreenLayout(webView)
        tabs[id] = record
        if (activate || activeTabId == null) activeTabId = id
        publishStateLocked()
        return record
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSafeSettings(webView: WebView) {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.safeBrowsingEnabled = true
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
    }

    private fun ensureOffscreenLayout(webView: WebView) {
        if (webView.parent != null && webView.width > 0 && webView.height > 0) return
        val wSpec = View.MeasureSpec.makeMeasureSpec(headlessWidthPx, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(headlessHeightPx, View.MeasureSpec.EXACTLY)
        webView.measure(wSpec, hSpec)
        webView.layout(0, 0, headlessWidthPx, headlessHeightPx)
    }

    private fun installObservationScript(record: TabRecord) {
        val script = HyObservationScript.bootstrapScript(record.bridge.currentToken())
        record.webView.evaluateJavascript(script, null)
    }

    private fun promoteToHeadedAndNotify(
        record: TabRecord,
        url: String,
        title: String,
        reason: HyNeedsYouReason,
        indicator: String,
    ): HyNeedsYouEvent {
        val event = synchronized(tabs) {
            val wasHeadless = record.mode == HyBrowserMode.Headless
            record.mode = HyBrowserMode.Headed
            record.needsYouReason = reason
            activeTabId = record.tabId
            publishStateLocked()
            val ev = HyNeedsYouEvent(
                tabId = record.tabId,
                url = url,
                title = title,
                reason = reason,
                indicator = indicator,
                promotedToHeaded = wasHeadless,
                detectedAtMs = System.currentTimeMillis(),
            )
            _activeNeedsYou.value = ev
            ev
        }
        needsYouCallback?.onNeedsYou(event)
        return event
    }

    private fun destroyTabLocked(tabId: String) {
        val rec = tabs.remove(tabId) ?: return
        rec.destroyed = true
        rec.bridge.cancelAll()
        rec.pendingPageLoad?.cancel()
        val parent = rec.webView.parent as? ViewGroup
        parent?.removeView(rec.webView)
        rec.webView.removeJavascriptInterface(HyObservationScript.BRIDGE_NAME)
        rec.webView.stopLoading()
        rec.webView.destroy()
    }

    private suspend fun evaluateJsRaw(webView: WebView, script: String): String? {
        val deferred = CompletableDeferred<String?>()
        return try {
            withContext(Dispatchers.Main.immediate) {
                webView.evaluateJavascript(script) { value ->
                    deferred.complete(value)
                }
            }
            withTimeoutOrNull(clampedActionTimeoutMs) { deferred.await() }
        } catch (ce: CancellationException) {
            deferred.cancel()
            throw ce
        }
    }

    private fun parseJsonResultObject(raw: String): JSONObject? {
        val unwrapped = decodeJsString(raw) ?: return null
        if (unwrapped == "null" || unwrapped.isBlank()) return null
        return runCatching { JSONObject(unwrapped) }.getOrNull()
    }

    private fun decodeJsString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return if (raw.startsWith("\"") && raw.endsWith("\"")) {
            runCatching { JSONArray("[$raw]").optString(0) }.getOrNull()
        } else {
            raw
        }
    }

    companion object {
        const val DEFAULT_MAX_TABS: Int = 8
        const val DEFAULT_HEADLESS_WIDTH_PX: Int = 1080
        const val DEFAULT_HEADLESS_HEIGHT_PX: Int = 1920
        private const val DEFAULT_LOAD_TIMEOUT_MS: Long = 20_000L
        private const val DEFAULT_EVAL_TIMEOUT_MS: Long = 10_000L
    }
}
