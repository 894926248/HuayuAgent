package com.huayu.agent.platform.browser

import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Abstract UNIX-socket forwarding contract implemented by `Hyzuku` (wireless ADB / Device Owner)
 * to expose Chrome's `@chrome_devtools_remote` abstract socket on a loopback local port.
 *
 * Kept as a pure contract so `:platform-browser` has zero hard dependency on `:platform-shizuku`.
 */
interface HyzukuLocalSocketForwarder {
    val abstractSocketName: String get() = CHROME_DEVTOOLS_REMOTE_SOCKET

    /**
     * Forwards [abstractSocketName] to an ephemeral loopback TCP port (`127.0.0.1:<localPort>`).
     * Returns the allocated loopback port or `null` if privilege / Chrome socket is unavailable.
     */
    suspend fun forwardToLoopback(abstractSocketName: String = this.abstractSocketName): Int?

    /** Tears down a previously created loopback forward. */
    suspend fun closeForward(localPort: Int)

    companion object {
        const val CHROME_DEVTOOLS_REMOTE_SOCKET: String = "chrome_devtools_remote"
    }
}

/**
 * Lightweight target metadata parsed from CDP `/json/list`.
 */
data class HyCdpTarget(
    val id: String,
    val title: String,
    val url: String,
    val type: String,
    val webSocketDebuggerUrl: String?,
)

/**
 * Minimal CDP session transport pluggable over WebSocket or forwarded loopback pipe.
 */
interface CdpSessionTransport {
    suspend fun listTargets(localPort: Int): List<HyCdpTarget>
    suspend fun sendCommand(targetId: String, method: String, paramsJson: String = "{}"): String?
    suspend fun close()
}

/**
 * Tier 2 Chrome CDP takeover adapter routed through `Hyzuku`'s `@chrome_devtools_remote` forward.
 *
 * Shares the exact same [HyObservationSpec] (`ROLE_ALIAS`, `sanitizeTrees`, `protected` redaction,
 * `stableRefs`, `maxNodes`/`maxChars` hard budgets) as the primary WebView engine.
 *
 * Cookie security invariant:
 * [syncSiteCookies] transfers cookies transiently in memory via [HyEphemeralCookie] (`CharArray`)
 * directly into [HyCookieSyncTarget]. Cookie names, values, and headers are NEVER logged, NEVER
 * appended to chat history, and NEVER returned to callers or models.
 */
class HyCdpBridgeAdapter(
    private val forwarder: HyzukuLocalSocketForwarder,
    private val transport: CdpSessionTransport,
    private val cookieTarget: HyCookieSyncTarget,
) : HyBrowserPort {
    override val backendKind: HyBrowserBackendKind = HyBrowserBackendKind.ChromeCdp

    private val stableRefs = StableRefRegistry()
    private val _tabsState = MutableStateFlow<List<HyTabInfo>>(emptyList())
    override val tabsState: StateFlow<List<HyTabInfo>> = _tabsState.asStateFlow()

    @Volatile private var forwardedPort: Int? = null
    @Volatile private var activeTargetId: String? = null

    suspend fun ensureConnected(): Int? {
        forwardedPort?.let { return it }
        val port = forwarder.forwardToLoopback(HyzukuLocalSocketForwarder.CHROME_DEVTOOLS_REMOTE_SOCKET)
            ?: return null
        forwardedPort = port
        return port
    }

    /**
     * In-memory cookie handoff from the attached Chrome CDP target into the WebView cookie pool.
     * Returns only [CookieSyncSummary] counts — zero cookie names or values escape this function.
     */
    suspend fun syncSiteCookies(origin: String, targetId: String? = null): CookieSyncSummary {
        val normalizedOrigin = HyBrowserCookiePool.normalizeOrigin(origin)
            ?: return CookieSyncSummary(
                origin = "",
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "INVALID_ORIGIN",
            )
        if (ensureConnected() == null) {
            return CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "CDP_UNAVAILABLE",
            )
        }
        val resolvedTarget = targetId ?: activeTargetId
            ?: refreshTargets().firstOrNull()?.id
            ?: return CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "NO_CDP_TARGET",
            )

        val params = JSONObject().put("urls", JSONArray().put(normalizedOrigin)).toString()
        val rawResponse = transport.sendCommand(resolvedTarget, "Network.getCookies", params)
            ?: return CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "CDP_READ_FAILED",
            )

        val ephemeral = ArrayList<HyEphemeralCookie>()
        return try {
            val root = JSONObject(rawResponse)
            val resultObj = root.optJSONObject("result") ?: root
            val cookiesArr = resultObj.optJSONArray("cookies") ?: JSONArray()
            for (i in 0 until cookiesArr.length()) {
                val c = cookiesArr.optJSONObject(i) ?: continue
                val name = c.optString("name", "")
                val valueStr = c.optString("value", "")
                if (name.isBlank()) continue
                ephemeral.add(
                    HyEphemeralCookie(
                        name = name,
                        value = valueStr.toCharArray(),
                        domain = c.optString("domain", ""),
                        path = c.optString("path", "/"),
                        secure = c.optBoolean("secure", true),
                        httpOnly = c.optBoolean("httpOnly", true),
                        expiresEpochSeconds = c.optDouble("expires", -1.0)
                            .takeIf { it > 0.0 }
                            ?.toLong(),
                    ),
                )
            }
            // cookieTarget.applySiteCookies unconditionally zeroes every CharArray in finally.
            cookieTarget.applySiteCookies(normalizedOrigin, ephemeral)
        } catch (_: Throwable) {
            ephemeral.forEach(HyEphemeralCookie::clear)
            CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "COOKIE_PARSE_FAILED",
            )
        } finally {
            ephemeral.forEach(HyEphemeralCookie::clear)
        }
    }

    private suspend fun refreshTargets(): List<HyCdpTarget> {
        val port = ensureConnected() ?: return emptyList()
        val targets = transport.listTargets(port).filter { it.type == "page" }
        if (activeTargetId == null && targets.isNotEmpty()) {
            activeTargetId = targets.first().id
        }
        val activeId = activeTargetId
        _tabsState.value = targets.map { t ->
            HyTabInfo(
                tabId = t.id,
                title = t.title,
                url = t.url,
                mode = HyBrowserMode.Headed,
                backend = HyBrowserBackendKind.ChromeCdp,
                isActive = t.id == activeId,
                isLoading = false,
                canGoBack = false,
                canGoForward = false,
            )
        }
        return targets
    }

    private suspend fun resolveTargetId(requestedId: String?): String? {
        if (!requestedId.isNullOrBlank()) return requestedId
        activeTargetId?.let { return it }
        return refreshTargets().firstOrNull()?.id
    }

    override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> {
        if (!HyBrowserCookiePool.isAllowedNavigationUrl(command.url)) {
            return HyBrowserActionResult.failure(
                backendKind,
                HyBrowserErrors.permissionDenied("Blocked disallowed URL scheme"),
            )
        }
        val targetId = resolveTargetId(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        val res = transport.sendCommand(
            targetId,
            "Page.navigate",
            JSONObject().put("url", command.url).toString(),
        ) ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("CDP navigate failed"))
        if (res.contains("\"errorText\"")) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("CDP navigation error"))
        }
        stableRefs.clear()
        val updated = refreshTargets().firstOrNull { it.id == targetId }
        val info = HyTabInfo(
            tabId = targetId,
            title = updated?.title.orEmpty(),
            url = command.url,
            mode = HyBrowserMode.Headed,
            backend = backendKind,
            isActive = true,
            isLoading = false,
            canGoBack = false,
            canGoForward = false,
        )
        activeTargetId = targetId
        return HyBrowserActionResult.success(backendKind, info)
    }

    override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> {
        if (ensureConnected() == null) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        }
        when (command.action) {
            HyBrowserCommand.Tabs.TabAction.List -> Unit
            HyBrowserCommand.Tabs.TabAction.Switch -> {
                val id = command.tabId
                    ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.invalidArgument("tabId required"))
                activeTargetId = id
            }
            HyBrowserCommand.Tabs.TabAction.Close -> {
                val id = resolveTargetId(command.tabId)
                    ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.notFound("Target not found"))
                transport.sendCommand(id, "Target.closeTarget", JSONObject().put("targetId", id).toString())
                if (activeTargetId == id) activeTargetId = null
            }
        }
        refreshTargets()
        return HyBrowserActionResult.success(backendKind, _tabsState.value)
    }

    override suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot> {
        val targetId = resolveTargetId(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        val raw = transport.sendCommand(targetId, "Accessibility.getFullAXTree")
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("CDP AX tree read failed"))
        val rootObj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("Malformed CDP AX response"))
        val nodesArr = rootObj.optJSONObject("result")?.optJSONArray("nodes")
            ?: rootObj.optJSONArray("nodes")
            ?: JSONArray()
        val tabMeta = _tabsState.value.firstOrNull { it.tabId == targetId }
        val wrapped = JSONArray().put(
            JSONObject()
                .put(
                    "frame",
                    JSONObject()
                        .put("frameId", targetId)
                        .put("url", tabMeta?.url.orEmpty()),
                )
                .put("tree", JSONObject().put("nodes", nodesArr)),
        )
        val trees = HyObservationSpec.parseTreesJson(wrapped)
        val rendered = HyObservationRenderer.render(
            trees = trees,
            stableRefs = stableRefs,
            mode = command.mode,
            budget = command.budget,
        )
        return HyBrowserActionResult.success(
            backendKind,
            HyObservationSnapshot(
                tabId = targetId,
                backend = backendKind,
                mode = command.mode,
                url = tabMeta?.url.orEmpty(),
                title = tabMeta?.title.orEmpty(),
                text = rendered.text,
                nodeCount = rendered.nodeCount,
                truncated = rendered.truncated,
                refs = rendered.refs,
            ),
        )
    }

    override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> =
        cdpEvalAction(command.tabId, HyObservationScript.clickCall(resolveNodeKey(command.ref), command.selector))

    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
        cdpEvalAction(
            command.tabId,
            HyObservationScript.typeCall(
                resolveNodeKey(command.ref),
                command.selector,
                command.text,
                command.clearFirst,
                command.submit,
            ),
        )

    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> =
        cdpEvalAction(command.tabId, HyObservationScript.pressCall(resolveNodeKey(command.ref), command.selector, command.key))

    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> =
        cdpEvalAction(command.tabId, HyObservationScript.selectCall(resolveNodeKey(command.ref), command.selector, command.value))

    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
        cdpEvalAction(
            command.tabId,
            HyObservationScript.scrollCall(resolveNodeKey(command.ref), command.selector, command.direction, command.amountPx),
        )

    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        cdpEvalAction(command.tabId, HyObservationScript.waitConditionCall(command.condition))

    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> {
        val targetId = resolveTargetId(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        val raw = transport.sendCommand(
            targetId,
            "Runtime.evaluate",
            JSONObject()
                .put("expression", command.script)
                .put("returnByValue", true)
                .toString(),
        ) ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("CDP evaluate failed"))
        return HyBrowserActionResult.success(
            backendKind,
            HyBrowserErrors.sanitizeMessage(raw, command.maxResultChars.coerceIn(100, 64_000)),
        )
    }

    override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> {
        val targetId = resolveTargetId(command.tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        val raw = transport.sendCommand(
            targetId,
            "Page.captureScreenshot",
            JSONObject().put("format", "png").toString(),
        ) ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("CDP screenshot failed"))
        val data = runCatching {
            JSONObject(raw).optJSONObject("result")?.optString("data")
        }.getOrNull().orEmpty()
        if (data.isBlank()) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.internal("Empty CDP screenshot payload"))
        }
        val bytes = Base64.getDecoder().decode(data)
        return HyBrowserActionResult.success(
            backendKind,
            HyScreenshotResult(tabId = targetId, width = command.maxWidth, height = command.maxHeight, pngBytes = bytes),
        )
    }

    override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> {
        val snap = snapshot(
            HyBrowserCommand.Snapshot(
                tabId = command.tabId,
                mode = HyObservationMode.Readable,
                budget = HyObservationBudget(maxChars = command.maxChars),
            ),
        )
        if (!snap.ok || snap.value == null) {
            return HyBrowserActionResult.failure(
                backendKind,
                snap.problem ?: HyBrowserErrors.unavailable("Article extraction failed"),
            )
        }
        val obs = snap.value
        return HyBrowserActionResult.success(
            backendKind,
            HyArticleSnapshot(
                tabId = obs.tabId,
                url = obs.url,
                title = obs.title,
                byline = null,
                content = obs.text,
                charCount = obs.text.length,
                truncated = obs.truncated,
            ),
        )
    }

    override suspend fun shutdown() {
        runCatching { transport.close() }
        forwardedPort?.let { port ->
            runCatching { forwarder.closeForward(port) }
        }
        forwardedPort = null
        activeTargetId = null
        stableRefs.clear()
        _tabsState.value = emptyList()
    }

    private fun resolveNodeKey(ref: String?): String? {
        if (ref.isNullOrBlank()) return null
        return stableRefs.lookupByRef(ref)?.backendNodeId ?: ref
    }

    private suspend fun cdpEvalAction(tabId: String?, expression: String): HyBrowserActionResult<String> {
        val res = evalJs(HyBrowserCommand.EvalJs(tabId = tabId, script = expression))
        return if (res.ok) {
            HyBrowserActionResult.success(backendKind, res.value ?: "ok")
        } else {
            HyBrowserActionResult.failure(
                backendKind,
                res.problem ?: HyBrowserErrors.unavailable("CDP action failed"),
            )
        }
    }
}
