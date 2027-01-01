package com.huayu.agent.platform.browser

import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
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
) {
    override fun toString(): String =
        "HyCdpTarget(id=$id, type=$type, hasWsUrl=${!webSocketDebuggerUrl.isNullOrBlank()})"
}

data class HyCdpRpcError(
    val code: Int,
    val message: String,
) {
    override fun toString(): String =
        "HyCdpRpcError(code=$code, message=${HyBrowserErrors.sanitizeMessage(message)})"
}

class HyCdpRpcResponse(
    val id: Long?,
    val result: JSONObject?,
    val error: HyCdpRpcError?,
) {
    val isSuccess: Boolean get() = error == null && result != null

    override fun toString(): String =
        "HyCdpRpcResponse(id=$id, hasResult=${result != null}, error=$error)"
}

data class HyCdpNavigateResult(
    val ok: Boolean,
    val frameId: String? = null,
    val loaderId: String? = null,
    val errorText: String? = null,
) {
    override fun toString(): String =
        "HyCdpNavigateResult(ok=$ok, frameId=$frameId, errorText=${errorText?.let(HyBrowserErrors::sanitizeMessage)})"
}

class HyCdpEvaluateResult(
    val ok: Boolean,
    val value: String? = null,
    val errorDetail: String? = null,
) {
    override fun toString(): String =
        "HyCdpEvaluateResult(ok=$ok, valueLength=${value?.length ?: 0}, errorDetail=${errorDetail?.let(HyBrowserErrors::sanitizeMessage)})"
}

class HyCdpCookieParseResult(
    val cookies: List<HyEphemeralCookie>,
    val skippedCount: Int,
) {
    fun clearAll() {
        cookies.forEach(HyEphemeralCookie::clear)
    }

    override fun toString(): String =
        "HyCdpCookieParseResult(count=${cookies.size}, skipped=$skippedCount)"
}

/**
 * Pure Kotlin CDP JSON-RPC command builder and response parser shared by [HyCdpBridgeAdapter]
 * and pure JVM unit tests. Strictly redacts cookie values and error payloads.
 */
object HyCdpJsonRpc {
    fun buildRequest(id: Long, method: String, params: JSONObject = JSONObject()): String =
        JSONObject()
            .put("id", id)
            .put("method", method)
            .put("params", params)
            .toString()

    fun buildPageNavigate(id: Long, url: String): String =
        buildRequest(id, "Page.navigate", JSONObject().put("url", url))

    fun buildRuntimeEvaluate(
        id: Long,
        expression: String,
        returnByValue: Boolean = true,
        awaitPromise: Boolean = false,
    ): String = buildRequest(
        id,
        "Runtime.evaluate",
        JSONObject()
            .put("expression", expression)
            .put("returnByValue", returnByValue)
            .put("awaitPromise", awaitPromise),
    )

    fun buildGetCookies(id: Long, urls: List<String>): String = buildRequest(
        id,
        "Network.getCookies",
        JSONObject().put("urls", JSONArray().apply { urls.forEach(::put) }),
    )

    fun buildGetTargets(id: Long): String = buildRequest(id, "Target.getTargets")

    fun parseResponse(rawJson: String): HyCdpRpcResponse {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return HyCdpRpcResponse(
                id = null,
                result = null,
                error = HyCdpRpcError(-32700, "Malformed CDP JSON response"),
            )
        val id = if (obj.has("id") && !obj.isNull("id")) obj.optLong("id") else null
        val errObj = obj.optJSONObject("error")
        val error = errObj?.let {
            HyCdpRpcError(
                code = it.optInt("code", -32000),
                message = HyBrowserErrors.sanitizeMessage(it.optString("message", "CDP error")),
            )
        }
        val resultObj = obj.optJSONObject("result")
            ?: if (error == null && (obj.has("cookies") || obj.has("targetInfos") || obj.has("frameId"))) obj else null
        return HyCdpRpcResponse(id = id, result = resultObj, error = error)
    }

    fun parseTargetsResponse(rawJson: String, pagesOnly: Boolean = true): List<HyCdpTarget> {
        val response = parseResponse(rawJson)
        val arr = response.result?.optJSONArray("targetInfos")
            ?: runCatching { JSONArray(rawJson) }.getOrNull()
            ?: return emptyList()
        val out = ArrayList<HyCdpTarget>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val type = item.optString("type", "")
            if (pagesOnly && type != "page") continue
            val id = item.optString("targetId").ifBlank { item.optString("id") }
            if (id.isBlank()) continue
            out.add(
                HyCdpTarget(
                    id = id,
                    title = item.optString("title", ""),
                    url = item.optString("url", ""),
                    type = type,
                    webSocketDebuggerUrl = item.optString("webSocketDebuggerUrl").ifBlank { null },
                ),
            )
        }
        return out
    }

    fun parseNavigateResponse(rawJson: String): HyCdpNavigateResult {
        val response = parseResponse(rawJson)
        if (response.error != null) {
            return HyCdpNavigateResult(ok = false, errorText = response.error.message)
        }
        val res = response.result ?: return HyCdpNavigateResult(ok = false, errorText = "Empty CDP navigate response")
        val errorText = res.optString("errorText").takeIf { it.isNotBlank() }
        if (errorText != null) {
            return HyCdpNavigateResult(
                ok = false,
                frameId = res.optString("frameId").ifBlank { null },
                loaderId = res.optString("loaderId").ifBlank { null },
                errorText = HyBrowserErrors.sanitizeMessage(errorText),
            )
        }
        return HyCdpNavigateResult(
            ok = true,
            frameId = res.optString("frameId").ifBlank { null },
            loaderId = res.optString("loaderId").ifBlank { null },
        )
    }

    fun parseEvaluateResponse(rawJson: String, maxChars: Int = 16_000): HyCdpEvaluateResult {
        val limit = maxChars.coerceIn(HyEvalJsPolicy.MIN_RESULT_CHARS, HyEvalJsPolicy.MAX_RESULT_CHARS)
        val response = parseResponse(rawJson)
        if (response.error != null) {
            return HyCdpEvaluateResult(ok = false, errorDetail = response.error.message)
        }
        val res = response.result ?: return HyCdpEvaluateResult(ok = false, errorDetail = "Empty CDP evaluate response")
        val exception = res.optJSONObject("exceptionDetails")
        if (exception != null) {
            val detail = exception.optJSONObject("exception")?.optString("description")
                ?: exception.optString("text", "Script evaluation error")
            return HyCdpEvaluateResult(ok = false, errorDetail = HyBrowserErrors.sanitizeMessage(detail))
        }
        val inner = res.optJSONObject("result")
        val rawValue = when {
            inner == null -> res.toString()
            !inner.has("value") || inner.isNull("value") -> "null"
            else -> inner.opt("value")?.toString() ?: "null"
        }
        return HyCdpEvaluateResult(
            ok = true,
            value = HyBrowserErrors.sanitizeMessage(rawValue, maxLen = limit),
        )
    }

    /**
     * Parses CDP `Network.getCookies` response and strictly filters entries to [targetOrigin] host.
     * Cookie values are kept strictly in memory as [CharArray] and disallowed domains are dropped
     * immediately without copying their values into memory objects.
     */
    fun parseAndFilterCookies(rawJson: String, targetOrigin: String): HyCdpCookieParseResult {
        val normalizedOrigin = HyBrowserCookiePool.normalizeOrigin(targetOrigin)
            ?: return HyCdpCookieParseResult(emptyList(), skippedCount = 0)
        val targetHost = HyBrowserCookiePool.extractHost(normalizedOrigin)
        val response = parseResponse(rawJson)
        if (response.error != null) {
            return HyCdpCookieParseResult(emptyList(), skippedCount = 0)
        }
        val cookiesArr = response.result?.optJSONArray("cookies") ?: return HyCdpCookieParseResult(emptyList(), 0)
        val accepted = ArrayList<HyEphemeralCookie>(cookiesArr.length())
        var skipped = 0
        for (i in 0 until cookiesArr.length()) {
            val c = cookiesArr.optJSONObject(i)
            if (c == null) {
                skipped++
                continue
            }
            val name = c.optString("name", "")
            val domain = c.optString("domain", "")
            val path = c.optString("path", "/")
            if (name.isBlank() ||
                !HyBrowserCookiePool.isDomainAllowed(targetHost, domain) ||
                name.any { it == '\r' || it == '\n' || it == ';' || it == '=' || it == '\u0000' } ||
                path.any { it == '\r' || it == '\n' || it == ';' || it == '\u0000' } ||
                domain.any { it == '\r' || it == '\n' || it == ';' || it == '\u0000' }
            ) {
                skipped++
                continue
            }
            val valueStr = c.optString("value", "")
            if (valueStr.any { it == '\r' || it == '\n' || it == ';' || it == '\u0000' }) {
                skipped++
                continue
            }
            accepted.add(
                HyEphemeralCookie(
                    name = name,
                    value = valueStr.toCharArray(),
                    domain = domain,
                    path = path,
                    secure = c.optBoolean("secure", true),
                    httpOnly = c.optBoolean("httpOnly", true),
                    expiresEpochSeconds = c.optDouble("expires", -1.0)
                        .takeIf { it > 0.0 }
                        ?.toLong(),
                ),
            )
        }
        return HyCdpCookieParseResult(accepted, skippedCount = skipped)
    }
}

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
    private val allowEvalJs: Boolean = false,
) : HyBrowserPort {
    override val backendKind: HyBrowserBackendKind = HyBrowserBackendKind.ChromeCdp

    private val requestIds = AtomicLong(1L)
    private val stableRefs = StableRefRegistry()
    private val _tabsState = MutableStateFlow<List<HyTabInfo>>(emptyList())
    override val tabsState: StateFlow<List<HyTabInfo>> = _tabsState.asStateFlow()

    @Volatile private var forwardedPort: Int? = null
    @Volatile private var activeTargetId: String? = null

    override fun toString(): String =
        "HyCdpBridgeAdapter(backend=$backendKind, connected=${forwardedPort != null}, activeTargetId=$activeTargetId)"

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

        var parsed: HyCdpCookieParseResult? = null
        return try {
            val result = HyCdpJsonRpc.parseAndFilterCookies(rawResponse, normalizedOrigin)
            parsed = result
            // cookieTarget.applySiteCookies unconditionally zeroes every CharArray in finally.
            val applied = cookieTarget.applySiteCookies(normalizedOrigin, result.cookies)
            applied.copy(skippedCount = applied.skippedCount + result.skippedCount)
        } catch (_: Throwable) {
            parsed?.clearAll()
            CookieSyncSummary(
                origin = normalizedOrigin,
                syncedCount = 0,
                skippedCount = 0,
                ok = false,
                errorCode = "COOKIE_PARSE_FAILED",
            )
        } finally {
            parsed?.clearAll()
        }
    }

    private suspend fun refreshTargets(): List<HyCdpTarget> {
        val port = ensureConnected() ?: return emptyList()
        var targets = transport.listTargets(port).filter { it.type == "page" }
        if (targets.isEmpty()) {
            val probeId = activeTargetId ?: "browser"
            val rpcRaw = transport.sendCommand(probeId, "Target.getTargets")
            if (!rpcRaw.isNullOrBlank()) {
                targets = HyCdpJsonRpc.parseTargetsResponse(rpcRaw, pagesOnly = true)
            }
        }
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
        val navResult = HyCdpJsonRpc.parseNavigateResponse(res)
        if (!navResult.ok) {
            return HyBrowserActionResult.failure(
                backendKind,
                HyBrowserErrors.internal(navResult.errorText ?: "CDP navigation error"),
            )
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
        val detection = HyChallengeDetector.detect(
            trees = trees,
            url = tabMeta?.url.orEmpty(),
            title = tabMeta?.title.orEmpty(),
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
                needsYouReason = detection?.primaryReason,
                needsYouIndicator = detection?.indicator,
                challengeFlags = detection?.flags.orEmpty(),
            ),
        )
    }

    override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> {
        val nodeKey = when (val r = HyRefValidator.resolve(stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, r.problem)
            is HyRefValidator.Resolution.Resolved -> r.backendNodeId
        }
        return cdpEvalAction(command.tabId, HyObservationScript.clickCall(nodeKey, command.selector))
    }

    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> {
        if (command.text.length > HyBrowserJsBridge.MAX_TYPE_TEXT_CHARS) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.invalidArgument("type text exceeds max length"))
        }
        val nodeKey = when (val r = HyRefValidator.resolve(stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, r.problem)
            is HyRefValidator.Resolution.Resolved -> r.backendNodeId
        }
        return cdpEvalAction(
            command.tabId,
            HyObservationScript.typeCall(nodeKey, command.selector, command.text, command.clearFirst, command.submit),
        )
    }

    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> {
        if (command.key.isBlank() || command.key.length > HyBrowserJsBridge.MAX_KEY_NAME_CHARS) {
            return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.invalidArgument("Invalid key name"))
        }
        val nodeKey = when (val r = HyRefValidator.resolve(stableRefs, command.ref, command.selector, requireTarget = false)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, r.problem)
            is HyRefValidator.Resolution.Resolved -> r.backendNodeId
        }
        return cdpEvalAction(command.tabId, HyObservationScript.pressCall(nodeKey, command.selector, command.key.trim()))
    }

    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> {
        val nodeKey = when (val r = HyRefValidator.resolve(stableRefs, command.ref, command.selector, requireTarget = true)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, r.problem)
            is HyRefValidator.Resolution.Resolved -> r.backendNodeId
        }
        return cdpEvalAction(command.tabId, HyObservationScript.selectCall(nodeKey, command.selector, command.value))
    }

    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> {
        val nodeKey = when (val r = HyRefValidator.resolve(stableRefs, command.ref, command.selector, requireTarget = false)) {
            is HyRefValidator.Resolution.Invalid -> return HyBrowserActionResult.failure(backendKind, r.problem)
            is HyRefValidator.Resolution.Resolved -> r.backendNodeId
        }
        return cdpEvalAction(
            command.tabId,
            HyObservationScript.scrollCall(nodeKey, command.selector, command.direction, command.amountPx),
        )
    }

    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        cdpEvalAction(command.tabId, HyObservationScript.waitConditionCall(command.condition))

    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> {
        val denied = HyEvalJsPolicy.validate(command.script, allowEvalJs)
        if (denied != null) {
            return HyBrowserActionResult.failure(backendKind, denied)
        }
        return sendEvalExpression(command.tabId, command.script, command.maxResultChars)
    }

    private suspend fun sendEvalExpression(
        tabId: String?,
        expression: String,
        maxResultChars: Int = 16_000,
    ): HyBrowserActionResult<String> {
        val targetId = resolveTargetId(tabId)
            ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("Chrome CDP socket unavailable"))
        val raw = transport.sendCommand(
            targetId,
            "Runtime.evaluate",
            JSONObject()
                .put("id", requestIds.getAndIncrement())
                .put("expression", expression)
                .put("returnByValue", true)
                .toString(),
        ) ?: return HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("CDP evaluate failed"))
        val evalResult = HyCdpJsonRpc.parseEvaluateResponse(raw, maxResultChars)
        return if (evalResult.ok) {
            HyBrowserActionResult.success(backendKind, evalResult.value ?: "null")
        } else {
            HyBrowserActionResult.failure(
                backendKind,
                HyBrowserErrors.internal(evalResult.errorDetail ?: "CDP evaluate error"),
            )
        }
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

    private suspend fun cdpEvalAction(tabId: String?, expression: String): HyBrowserActionResult<String> {
        val res = sendEvalExpression(tabId = tabId, expression = expression)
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
