package com.huayu.agent.platform.browser

import android.webkit.JavascriptInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * `@JavascriptInterface` surface mounted per tab inside `HyBrowser` WebViews.
 *
 * Exposes the 12 `HyBrowser` commands (`open`, `tabs`, `snapshot`, `click`, `type`, `press`,
 * `select`, `scroll`, `wait_for`, `eval_js`, `screenshot`, `extract_article`) plus read-only
 * `reportNeedsYou` gate notifications.
 *
 * Security invariants:
 * - Every call requires the per-tab cryptographically random [bridgeToken] verified in constant time.
 * - Untrusted page scripts cannot read cookies, credentials, or invoke privileged host operations.
 * - Bridge methods never block the WebView main thread; async commands run on [dispatchScope] and
 *   emit bounded JSON envelopes without raw stack traces.
 */
class HyBrowserJsBridge(
    private val tabId: String,
    @Volatile private var bridgeToken: String,
    private val portProvider: () -> HyBrowserPort,
    private val dispatchScope: CoroutineScope,
    private val onNeedsYouDetected: (tabId: String, url: String, title: String, reason: HyNeedsYouReason, indicator: String) -> Unit,
    private val onAsyncResult: ((requestId: String, method: String, responseJson: String) -> Unit)? = null,
    private val allowEvalJs: Boolean = false,
) {
    private val inFlightJobs = ConcurrentHashMap<String, Job>()

    fun currentToken(): String = bridgeToken

    fun rotateToken(): String {
        val next = generateToken()
        bridgeToken = next
        return next
    }

    fun cancelPending(requestId: String): Boolean {
        val job = inFlightJobs.remove(requestId) ?: return false
        job.cancel()
        return true
    }

    fun cancelAll() {
        val jobs = inFlightJobs.values.toList()
        inFlightJobs.clear()
        jobs.forEach { it.cancel() }
    }

    fun pendingCount(): Int = inFlightJobs.size

    private fun verifyToken(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        val expectedBytes = bridgeToken.toByteArray(StandardCharsets.UTF_8)
        val actualBytes = candidate.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedBytes, actualBytes)
    }

    private fun errorJson(code: String, detail: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("detail", HyBrowserErrors.sanitizeMessage(detail))
        .toString()

    private fun deniedJson(detail: String = "Invalid bridge token"): String =
        errorJson("PERMISSION_DENIED", detail)

    private fun acceptedJson(requestId: String, method: String): String = JSONObject()
        .put("ok", true)
        .put("accepted", true)
        .put("requestId", requestId)
        .put("method", method)
        .put("tabId", tabId)
        .toString()

    private fun enqueueCommand(token: String?, method: String, paramsJson: String?): String {
        if (!verifyToken(token)) return deniedJson()
        if (method !in ALLOWED_METHODS) return errorJson("NOT_FOUND", "Unknown browser method")
        if (method == "eval_js" && !allowEvalJs) {
            return deniedJson("eval_js is disabled by default bridge policy")
        }
        val safeParams = paramsJson?.takeIf { it.isNotBlank() } ?: "{}"
        if (safeParams.length > MAX_PARAMS_CHARS) {
            return errorJson("INVALID_ARGUMENT", "Params payload exceeds max size")
        }
        val requestId = "hyjs_${generateToken().take(12)}"
        val job = dispatchScope.launch {
            try {
                val responseJson = HyBrowserJsonCodec.dispatchRaw(
                    port = portProvider(),
                    method = method,
                    paramsJson = safeParams,
                    defaultTabId = tabId,
                    allowEvalJs = allowEvalJs,
                )
                onAsyncResult?.invoke(requestId, method, responseJson)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val safeMsg = HyBrowserErrors.sanitizeMessage(t.message ?: "Bridge dispatch failed")
                onAsyncResult?.invoke(requestId, method, errorJson("INTERNAL_ERROR", safeMsg))
            } finally {
                inFlightJobs.remove(requestId)
            }
        }
        inFlightJobs[requestId] = job
        return acceptedJson(requestId, method)
    }

    @JavascriptInterface
    fun reportNeedsYou(token: String?, payloadJson: String?): Boolean {
        if (!verifyToken(token) || payloadJson.isNullOrBlank()) return false
        if (payloadJson.length > MAX_PARAMS_CHARS) return false
        val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return false
        val reason = HyNeedsYouReason.fromWireName(obj.optString("reason")) ?: return false
        val url = HyObservationSpec.clean(obj.optString("url"), 300)
        val title = HyObservationSpec.clean(obj.optString("title"), 160)
        val indicator = HyObservationSpec.clean(obj.optString("indicator"), 80)
        onNeedsYouDetected(tabId, url, title, reason, indicator)
        return true
    }

    @JavascriptInterface
    fun open(token: String?, paramsJson: String?): String = enqueueCommand(token, "open", paramsJson)

    @JavascriptInterface
    fun tabs(token: String?, paramsJson: String?): String = enqueueCommand(token, "tabs", paramsJson)

    @JavascriptInterface
    fun snapshot(token: String?, paramsJson: String?): String = enqueueCommand(token, "snapshot", paramsJson)

    @JavascriptInterface
    fun click(token: String?, paramsJson: String?): String = enqueueCommand(token, "click", paramsJson)

    @JavascriptInterface
    fun type(token: String?, paramsJson: String?): String = enqueueCommand(token, "type", paramsJson)

    @JavascriptInterface
    fun press(token: String?, paramsJson: String?): String = enqueueCommand(token, "press", paramsJson)

    @JavascriptInterface
    fun select(token: String?, paramsJson: String?): String = enqueueCommand(token, "select", paramsJson)

    @JavascriptInterface
    fun scroll(token: String?, paramsJson: String?): String = enqueueCommand(token, "scroll", paramsJson)

    @JavascriptInterface
    fun wait_for(token: String?, paramsJson: String?): String = enqueueCommand(token, "wait_for", paramsJson)

    @JavascriptInterface
    fun eval_js(token: String?, paramsJson: String?): String = enqueueCommand(token, "eval_js", paramsJson)

    @JavascriptInterface
    fun screenshot(token: String?, paramsJson: String?): String = enqueueCommand(token, "screenshot", paramsJson)

    @JavascriptInterface
    fun extract_article(token: String?, paramsJson: String?): String = enqueueCommand(token, "extract_article", paramsJson)

    companion object {
        const val MAX_PARAMS_CHARS: Int = 64_000
        const val MAX_TYPE_TEXT_CHARS: Int = 16_000
        const val MAX_KEY_NAME_CHARS: Int = 32
        private val ALLOWED_METHODS: Set<String> = setOf(
            "open", "tabs", "snapshot", "click", "type", "press",
            "select", "scroll", "wait_for", "eval_js", "screenshot", "extract_article",
        )
        private val random = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(24)
            random.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}

/**
 * JSON wire encoder/decoder shared by `HyBrowserJsBridge` and `HyBrowserRouter` (`core-rpc`).
 */
internal object HyBrowserJsonCodec {
    suspend fun dispatchRaw(
        port: HyBrowserPort,
        method: String,
        paramsJson: String,
        defaultTabId: String? = null,
        allowEvalJs: Boolean = false,
    ): String {
        if (paramsJson.length > HyBrowserJsBridge.MAX_PARAMS_CHARS) {
            return encodeResult(
                HyBrowserActionResult.failure<Unit>(
                    backend = port.backendKind,
                    problem = HyBrowserErrors.invalidArgument("Params payload exceeds max size"),
                ),
            )
        }
        val params = runCatching { JSONObject(paramsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return encodeResult(
                HyBrowserActionResult.failure<Unit>(
                    backend = port.backendKind,
                    problem = HyBrowserErrors.invalidArgument("Malformed JSON params"),
                ),
            )
        val tabId = params.optString("tabId").ifBlank { defaultTabId }
        val normalized = method.trim().removePrefix("browser.")

        return when (normalized) {
            "open" -> {
                val url = params.optString("url")
                val mode = if (params.optString("mode").equals("headed", ignoreCase = true)) {
                    HyBrowserMode.Headed
                } else {
                    HyBrowserMode.Headless
                }
                val res = port.open(
                    HyBrowserCommand.Open(
                        url = url,
                        tabId = params.optString("tabId").ifBlank { null },
                        mode = mode,
                        activate = params.optBoolean("activate", true),
                    ),
                )
                encodeResult(res) { tabToJson(it) }
            }

            "tabs" -> {
                val action = when (params.optString("action").lowercase()) {
                    "switch" -> HyBrowserCommand.Tabs.TabAction.Switch
                    "close" -> HyBrowserCommand.Tabs.TabAction.Close
                    else -> HyBrowserCommand.Tabs.TabAction.List
                }
                val res = port.tabs(HyBrowserCommand.Tabs(action = action, tabId = tabId))
                encodeResult(res) { list -> JSONArray().apply { list.forEach { put(tabToJson(it)) } } }
            }

            "snapshot" -> {
                val obsMode = HyObservationMode.entries.firstOrNull {
                    it.wireName.equals(params.optString("mode"), ignoreCase = true)
                } ?: HyObservationMode.Interactive
                val maxNodes = params.optInt("maxNodes", HyObservationBudget.DEFAULT_MAX_NODES)
                val defaultMaxChars = when (obsMode) {
                    HyObservationMode.Interactive -> HyObservationBudget.DEFAULT_MAX_CHARS_INTERACTIVE
                    HyObservationMode.Readable -> HyObservationBudget.DEFAULT_MAX_CHARS_READABLE
                    HyObservationMode.Full -> HyObservationBudget.DEFAULT_MAX_CHARS_FULL
                }
                val maxChars = params.optInt("maxChars", defaultMaxChars)
                val res = port.snapshot(
                    HyBrowserCommand.Snapshot(
                        tabId = tabId,
                        mode = obsMode,
                        budget = HyObservationBudget(maxNodes = maxNodes, maxChars = maxChars),
                        selector = params.optString("selector").ifBlank { null },
                    ),
                )
                encodeResult(res) { snap ->
                    JSONObject()
                        .put("tabId", snap.tabId)
                        .put("backend", snap.backend.name)
                        .put("mode", snap.mode.wireName)
                        .put("url", snap.url)
                        .put("title", snap.title)
                        .put("text", snap.text)
                        .put("nodeCount", snap.nodeCount)
                        .put("truncated", snap.truncated)
                        .put("needsYouReason", snap.needsYouReason?.wireName ?: JSONObject.NULL)
                        .put("needsYouIndicator", snap.needsYouIndicator ?: JSONObject.NULL)
                        .put(
                            "challengeFlags",
                            JSONArray().apply { snap.challengeFlags.forEach { put(it.wireName) } },
                        )
                        .put(
                            "refs",
                            JSONObject().apply {
                                snap.refs.forEach { (k, info) ->
                                    put(
                                        k,
                                        JSONObject()
                                            .put("ref", info.ref)
                                            .put("frameId", info.frameId)
                                            .put("role", info.role)
                                            .put("alias", info.alias)
                                            .put("name", info.name)
                                            .put("protected", info.protected),
                                    )
                                }
                            },
                        )
                }
            }

            "click" -> encodeResult(
                port.click(
                    HyBrowserCommand.Click(
                        tabId = tabId,
                        ref = params.optString("ref").ifBlank { null },
                        selector = params.optString("selector").ifBlank { null },
                    ),
                ),
            ) { it }

            "type" -> {
                val text = params.optString("text")
                if (text.length > HyBrowserJsBridge.MAX_TYPE_TEXT_CHARS) {
                    return encodeResult(
                        HyBrowserActionResult.failure<Unit>(
                            backend = port.backendKind,
                            problem = HyBrowserErrors.invalidArgument("type text exceeds max length"),
                        ),
                    )
                }
                encodeResult(
                    port.type(
                        HyBrowserCommand.Type(
                            tabId = tabId,
                            ref = params.optString("ref").ifBlank { null },
                            selector = params.optString("selector").ifBlank { null },
                            text = text,
                            clearFirst = params.optBoolean("clearFirst", true),
                            submit = params.optBoolean("submit", false),
                        ),
                    ),
                ) { it }
            }

            "press" -> {
                val key = params.optString("key", "Enter").trim()
                if (key.isEmpty() || key.length > HyBrowserJsBridge.MAX_KEY_NAME_CHARS) {
                    return encodeResult(
                        HyBrowserActionResult.failure<Unit>(
                            backend = port.backendKind,
                            problem = HyBrowserErrors.invalidArgument("Invalid key name"),
                        ),
                    )
                }
                encodeResult(
                    port.press(
                        HyBrowserCommand.Press(
                            tabId = tabId,
                            key = key,
                            ref = params.optString("ref").ifBlank { null },
                            selector = params.optString("selector").ifBlank { null },
                        ),
                    ),
                ) { it }
            }

            "select" -> encodeResult(
                port.select(
                    HyBrowserCommand.Select(
                        tabId = tabId,
                        ref = params.optString("ref").ifBlank { null },
                        selector = params.optString("selector").ifBlank { null },
                        value = params.optString("value"),
                    ),
                ),
            ) { it }

            "scroll" -> {
                val direction = HyScrollDirection.entries.firstOrNull {
                    it.wireName.equals(params.optString("direction"), ignoreCase = true)
                } ?: HyScrollDirection.Down
                encodeResult(
                    port.scroll(
                        HyBrowserCommand.Scroll(
                            tabId = tabId,
                            direction = direction,
                            amountPx = params.optInt("amountPx", 600),
                            ref = params.optString("ref").ifBlank { null },
                            selector = params.optString("selector").ifBlank { null },
                        ),
                    ),
                ) { it }
            }

            "wait_for" -> encodeResult(
                port.waitFor(
                    HyBrowserCommand.WaitFor(
                        tabId = tabId,
                        condition = HyWaitCondition(
                            selector = params.optString("selector").ifBlank { null },
                            text = params.optString("text").ifBlank { null },
                            urlContains = params.optString("urlContains").ifBlank { null },
                            timeoutMs = params.optLong("timeoutMs", HyWaitCondition.DEFAULT_TIMEOUT_MS),
                            pollIntervalMs = params.optLong("pollIntervalMs", HyWaitCondition.DEFAULT_POLL_INTERVAL_MS),
                        ),
                    ),
                ),
            ) { it }

            "eval_js" -> {
                val script = params.optString("script")
                val denied = HyEvalJsPolicy.validate(script, allowEvalJs)
                if (denied != null) {
                    return encodeResult(
                        HyBrowserActionResult.failure<Unit>(
                            backend = port.backendKind,
                            problem = denied,
                        ),
                    )
                }
                encodeResult(
                    port.evalJs(
                        HyBrowserCommand.EvalJs(
                            tabId = tabId,
                            script = script,
                            maxResultChars = params.optInt("maxResultChars", 16_000)
                                .coerceIn(HyEvalJsPolicy.MIN_RESULT_CHARS, HyEvalJsPolicy.MAX_RESULT_CHARS),
                        ),
                    ),
                ) { it }
            }

            "screenshot" -> encodeResult(
                port.screenshot(
                    HyBrowserCommand.Screenshot(
                        tabId = tabId,
                        maxWidth = params.optInt("maxWidth", 1080),
                        maxHeight = params.optInt("maxHeight", 1920),
                    ),
                ),
            ) { shot ->
                JSONObject()
                    .put("tabId", shot.tabId)
                    .put("width", shot.width)
                    .put("height", shot.height)
                    .put("mimeType", shot.mimeType)
                    .put("truncated", shot.truncated)
                    .put("base64", Base64.getEncoder().encodeToString(shot.pngBytes))
            }

            "extract_article" -> encodeResult(
                port.extractArticle(
                    HyBrowserCommand.ExtractArticle(
                        tabId = tabId,
                        maxChars = params.optInt("maxChars", HyObservationBudget.DEFAULT_MAX_CHARS_READABLE),
                    ),
                ),
            ) { art ->
                JSONObject()
                    .put("tabId", art.tabId)
                    .put("url", art.url)
                    .put("title", art.title)
                    .put("byline", art.byline ?: JSONObject.NULL)
                    .put("content", art.content)
                    .put("charCount", art.charCount)
                    .put("truncated", art.truncated)
            }

            else -> encodeResult(
                HyBrowserActionResult.failure<Unit>(
                    backend = port.backendKind,
                    problem = HyBrowserErrors.notFound("Unknown browser method: $method"),
                ),
            )
        }
    }

    private fun tabToJson(tab: HyTabInfo): JSONObject = JSONObject()
        .put("tabId", tab.tabId)
        .put("title", tab.title)
        .put("url", tab.url)
        .put("mode", tab.mode.name.lowercase())
        .put("backend", tab.backend.name)
        .put("isActive", tab.isActive)
        .put("isLoading", tab.isLoading)
        .put("canGoBack", tab.canGoBack)
        .put("canGoForward", tab.canGoForward)
        .put("needsYouReason", tab.needsYouReason?.wireName ?: JSONObject.NULL)

    internal fun <T> encodeResult(
        result: HyBrowserActionResult<T>,
        valueEncoder: ((T) -> Any?)? = null,
    ): String {
        val obj = JSONObject()
            .put("ok", result.ok)
            .put("backend", result.backend.name)
        if (result.value != null && valueEncoder != null) {
            obj.put("result", valueEncoder(result.value))
        }
        result.summary?.let { obj.put("summary", it) }
        result.problem?.let { p ->
            obj.put(
                "problem",
                JSONObject()
                    .put("typeUri", p.typeUri)
                    .put("title", p.title)
                    .put("status", p.status)
                    .put("code", p.code)
                    .put("detail", p.detail)
                    .put("retryable", p.retryable)
                    .put("userAction", p.userAction ?: JSONObject.NULL),
            )
        }
        result.needsYou?.let { e ->
            obj.put(
                "needsYou",
                JSONObject()
                    .put("tabId", e.tabId)
                    .put("url", e.url)
                    .put("title", e.title)
                    .put("reason", e.reason.wireName)
                    .put("indicator", e.indicator)
                    .put("promotedToHeaded", e.promotedToHeaded)
                    .put("detectedAtMs", e.detectedAtMs),
            )
        }
        return obj.toString()
    }
}
