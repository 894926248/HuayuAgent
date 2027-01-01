package com.huayu.agent.platform.browser

import com.huayu.agent.bridge.contracts.RpcProblemDetails
import kotlinx.coroutines.flow.StateFlow

/**
 * Execution visibility mode for built-in `HyBrowser` tabs.
 */
enum class HyBrowserMode {
    /** Attached to the visible Compose `HyBrowserPanel` surface. */
    Headed,

    /** Detached off-screen WebView sharing the same cookie/session pool. */
    Headless,
}

/**
 * Three-tier `HyBrowser` backend hierarchy.
 */
enum class HyBrowserBackendKind {
    /** Primary: built-in Android `WebView` dual-mode (0 MB incremental binary size). */
    WebView,

    /** Tier 2: Chrome CDP takeover forwarded via `Hyzuku` (`@chrome_devtools_remote`). */
    ChromeCdp,

    /** Tier 3: Foreground-only `AccessibilityNodeInfo` fallback using the same `ROLE_ALIAS` tree. */
    AccessibilityFallback,
}

/**
 * Observation rendering mode matching Orca `observation.js`.
 */
enum class HyObservationMode(val wireName: String) {
    Interactive("interactive"),
    Readable("readable"),
    Full("full"),
}

/**
 * Hard node and character budgets enforced across every observation tier.
 */
data class HyObservationBudget(
    val maxNodes: Int = DEFAULT_MAX_NODES,
    val maxChars: Int = DEFAULT_MAX_CHARS_INTERACTIVE,
) {
    fun clampedNodes(): Int = maxNodes.coerceIn(MIN_NODES, MAX_NODES)

    fun clampedChars(mode: HyObservationMode): Int = when (mode) {
        HyObservationMode.Interactive -> maxChars.coerceIn(MIN_CHARS, MAX_CHARS_INTERACTIVE)
        HyObservationMode.Readable -> maxChars.coerceIn(MIN_CHARS, MAX_CHARS_READABLE)
        HyObservationMode.Full -> maxChars.coerceIn(MIN_CHARS_FULL, MAX_CHARS_FULL)
    }

    companion object {
        const val MIN_NODES: Int = 10
        const val DEFAULT_MAX_NODES: Int = 150
        const val MAX_NODES: Int = 2000

        const val MIN_CHARS: Int = 500
        const val MIN_CHARS_FULL: Int = 1000
        const val DEFAULT_MAX_CHARS_INTERACTIVE: Int = 24_000
        const val MAX_CHARS_INTERACTIVE: Int = 100_000
        const val DEFAULT_MAX_CHARS_READABLE: Int = 12_000
        const val MAX_CHARS_READABLE: Int = 50_000
        const val DEFAULT_MAX_CHARS_FULL: Int = 100_000
        const val MAX_CHARS_FULL: Int = 100_000
    }
}

/**
 * Reasons requiring manual user handoff via `Needs you`.
 *
 * Redline: `HyBrowser` NEVER attempts to solve, click through, wait out, or bypass
 * authentication, 2FA, or anti-bot / CAPTCHA challenges.
 */
enum class HyNeedsYouReason(val wireName: String) {
    LoginRequired("login_required"),
    TwoFactorRequired("two_factor_required"),
    HumanVerificationRequired("human_verification_required"),
    CaptchaDetected("captcha_detected");

    companion object {
        fun fromWireName(raw: String?): HyNeedsYouReason? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == normalized }
                ?: when (normalized) {
                    "captcha", "challenge_detected", "bot_challenge" -> CaptchaDetected
                    "2fa", "mfa", "otp" -> TwoFactorRequired
                    "login", "signin", "auth_required" -> LoginRequired
                    else -> null
                }
        }
    }
}

typealias NeedsYouReason = HyNeedsYouReason

/**
 * Structured event emitted when `HyBrowser` automatically promotes a tab to [HyBrowserMode.Headed]
 * and pauses automated actions for user intervention.
 */
data class HyNeedsYouEvent(
    val tabId: String,
    val url: String,
    val title: String,
    val reason: HyNeedsYouReason,
    val indicator: String,
    val promotedToHeaded: Boolean,
    val detectedAtMs: Long,
)

/**
 * Host callback wired to the `Needs you` decision card surface in `core-rpc` / UI.
 */
fun interface HyBrowserNeedsYouCallback {
    fun onNeedsYou(event: HyNeedsYouEvent)
}

/**
 * Snapshot metadata for one browser tab.
 */
data class HyTabInfo(
    val tabId: String,
    val title: String,
    val url: String,
    val mode: HyBrowserMode,
    val backend: HyBrowserBackendKind,
    val isActive: Boolean,
    val isLoading: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val needsYouReason: HyNeedsYouReason? = null,
)

/**
 * Observation output returned by `snapshot`.
 */
data class HyObservationSnapshot(
    val tabId: String,
    val backend: HyBrowserBackendKind,
    val mode: HyObservationMode,
    val url: String,
    val title: String,
    val text: String,
    val nodeCount: Int,
    val truncated: Boolean,
    val refs: Map<String, HyStableRefInfo>,
    val needsYouReason: HyNeedsYouReason? = null,
    val needsYouIndicator: String? = null,
    val challengeFlags: Set<HyNeedsYouReason> = emptySet(),
)

/**
 * Lightweight ref descriptor returned alongside an observation snapshot.
 */
data class HyStableRefInfo(
    val ref: String,
    val frameId: String,
    val role: String,
    val alias: String,
    val name: String,
    val protected: Boolean,
)

/**
 * Structured article output returned by `extract_article`.
 */
data class HyArticleSnapshot(
    val tabId: String,
    val url: String,
    val title: String,
    val byline: String?,
    val content: String,
    val charCount: Int,
    val truncated: Boolean,
)

/**
 * Screenshot capture result (bounded PNG payload).
 */
data class HyScreenshotResult(
    val tabId: String,
    val width: Int,
    val height: Int,
    val mimeType: String = "image/png",
    val pngBytes: ByteArray,
    val truncated: Boolean = false,
)

/**
 * Typed error constructor mapping browser failures to safe RFC 9457 [RpcProblemDetails].
 * Never carries raw stack traces, cookie values, or HTTP 426.
 */
object HyBrowserErrors {
    const val TYPE_BASE: String = "urn:huayu-agent:browser:"

    fun invalidArgument(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}invalid-argument",
        title = "Invalid browser argument",
        status = 400,
        code = "INVALID_ARGUMENT",
        detail = sanitizeMessage(detail),
        retryable = false,
    )

    fun notFound(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}not-found",
        title = "Browser target not found",
        status = 404,
        code = "NOT_FOUND",
        detail = sanitizeMessage(detail),
        retryable = false,
    )

    fun permissionDenied(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}permission-denied",
        title = "Browser action blocked",
        status = 403,
        code = "PERMISSION_DENIED",
        detail = sanitizeMessage(detail),
        retryable = false,
    )

    fun needsYou(reason: HyNeedsYouReason, detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}needs-you",
        title = "User takeover required",
        status = 409,
        code = "NEEDS_USER_TAKEOVER",
        detail = sanitizeMessage(detail),
        retryable = false,
        userAction = reason.wireName,
    )

    fun unavailable(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}unavailable",
        title = "Browser backend unavailable",
        status = 503,
        code = "BRIDGE_UNAVAILABLE",
        detail = sanitizeMessage(detail),
        retryable = true,
    )

    fun timedOut(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}timeout",
        title = "Browser operation timed out",
        status = 504,
        code = "BROWSER_TIMEOUT",
        detail = sanitizeMessage(detail),
        retryable = true,
    )

    fun internal(detail: String): RpcProblemDetails = RpcProblemDetails(
        typeUri = "${TYPE_BASE}internal",
        title = "Browser operation failed",
        status = 500,
        code = "INTERNAL_ERROR",
        detail = sanitizeMessage(detail),
        retryable = false,
    )

    internal fun sanitizeMessage(raw: String, maxLen: Int = 240): String {
        val singleLine = raw
            .replace(
                Regex("(?i)(set-cookie|cookie|authorization|bearer|x-api-key|x-auth-token|password|passwd|secret|token|sessionid|session_id|session|sid|jwt)\\s*[:=]\\s*[^;\\s,\"']+"),
                "$1=[REDACTED]",
            )
            .replace(Regex("(?i)(bearer)\\s+[A-Za-z0-9._~+/=-]{8,}"), "$1 [REDACTED]")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (singleLine.length > maxLen) singleLine.take((maxLen - 1).coerceAtLeast(0)) + "…" else singleLine
    }
}

/**
 * Strict validator for stable refs (`e1`, `e2`, ...) and backend DOM node keys.
 */
object HyRefValidator {
    private val STABLE_REF_REGEX = Regex("^e[1-9][0-9]{0,6}$")
    private val BACKEND_NODE_KEY_REGEX = Regex("^[A-Za-z0-9:._-]{1,128}$")

    fun isStableRefFormat(ref: String): Boolean = STABLE_REF_REGEX.matches(ref)

    fun isValidBackendNodeKey(key: String): Boolean = BACKEND_NODE_KEY_REGEX.matches(key)

    sealed interface Resolution {
        data class Resolved(val backendNodeId: String?) : Resolution
        data class Invalid(val problem: RpcProblemDetails) : Resolution
    }

    fun resolve(
        registry: StableRefRegistry,
        ref: String?,
        selector: String?,
        requireTarget: Boolean,
    ): Resolution {
        val cleanRef = ref?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSelector = selector?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanRef == null) {
            if (requireTarget && cleanSelector == null) {
                return Resolution.Invalid(HyBrowserErrors.invalidArgument("Action requires ref or selector"))
            }
            return Resolution.Resolved(null)
        }
        val entry = registry.lookupByRef(cleanRef)
        if (entry != null) {
            return Resolution.Resolved(entry.backendNodeId)
        }
        if (isStableRefFormat(cleanRef)) {
            return Resolution.Invalid(HyBrowserErrors.notFound("Stale or unknown ref: $cleanRef"))
        }
        if (!isValidBackendNodeKey(cleanRef)) {
            return Resolution.Invalid(HyBrowserErrors.invalidArgument("Invalid ref format"))
        }
        return Resolution.Resolved(cleanRef)
    }
}

/**
 * Security gate for `eval_js` calls across `HyBrowser` backends.
 */
object HyEvalJsPolicy {
    const val MAX_SCRIPT_CHARS: Int = 16_384
    const val MAX_RESULT_CHARS: Int = 64_000
    const val MIN_RESULT_CHARS: Int = 100

    private val BLOCKED_PATTERNS = listOf(
        Regex("(?i)\\bdocument\\s*\\.\\s*cookie\\b"),
        Regex("(?i)\\bwindow\\s*\\.\\s*localStorage\\b"),
        Regex("(?i)\\blocalStorage\\b"),
        Regex("(?i)\\bsessionStorage\\b"),
        Regex("(?i)\\bindexedDB\\b"),
        Regex("(?i)\\bchrome\\s*\\.\\s*cookies\\b"),
        Regex("(?i)\\bNetwork\\.getCookies\\b"),
        Regex("(?i)\\bHyBrowserBridge\\b"),
    )

    fun validate(script: String, allowEvalJs: Boolean): RpcProblemDetails? {
        if (!allowEvalJs) {
            return HyBrowserErrors.permissionDenied("eval_js is disabled by default policy")
        }
        if (script.isBlank()) {
            return HyBrowserErrors.invalidArgument("Script must not be blank")
        }
        if (script.length > MAX_SCRIPT_CHARS) {
            return HyBrowserErrors.invalidArgument("Script exceeds max length ($MAX_SCRIPT_CHARS chars)")
        }
        for (pattern in BLOCKED_PATTERNS) {
            if (pattern.containsMatchIn(script)) {
                return HyBrowserErrors.permissionDenied("eval_js blocked access to restricted browser storage or bridge")
            }
        }
        return null
    }
}

/**
 * Scroll direction for `scroll`.
 */
enum class HyScrollDirection(val wireName: String) {
    Up("up"),
    Down("down"),
    Left("left"),
    Right("right"),
    Top("top"),
    Bottom("bottom"),
}

/**
 * Wait target condition for `wait_for`.
 */
data class HyWaitCondition(
    val selector: String? = null,
    val text: String? = null,
    val urlContains: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    val clampedTimeoutMs: Long get() = timeoutMs.coerceIn(100L, MAX_TIMEOUT_MS)
    val clampedPollMs: Long get() = pollIntervalMs.coerceIn(50L, 1_000L)

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
        const val MAX_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_POLL_INTERVAL_MS: Long = 150L
    }
}

/**
 * Complete 12-operation command algebra for `HyBrowser`.
 */
sealed interface HyBrowserCommand {
    val wireMethod: String

    data class Open(
        val url: String,
        val tabId: String? = null,
        val mode: HyBrowserMode = HyBrowserMode.Headless,
        val activate: Boolean = true,
    ) : HyBrowserCommand {
        override val wireMethod: String = "open"
    }

    data class Tabs(
        val action: TabAction = TabAction.List,
        val tabId: String? = null,
    ) : HyBrowserCommand {
        override val wireMethod: String = "tabs"

        enum class TabAction(val wireName: String) {
            List("list"),
            Switch("switch"),
            Close("close"),
        }
    }

    data class Snapshot(
        val tabId: String? = null,
        val mode: HyObservationMode = HyObservationMode.Interactive,
        val budget: HyObservationBudget = HyObservationBudget(),
        val selector: String? = null,
    ) : HyBrowserCommand {
        override val wireMethod: String = "snapshot"
    }

    data class Click(
        val tabId: String? = null,
        val ref: String? = null,
        val selector: String? = null,
    ) : HyBrowserCommand {
        override val wireMethod: String = "click"
    }

    data class Type(
        val tabId: String? = null,
        val ref: String? = null,
        val selector: String? = null,
        val text: String,
        val clearFirst: Boolean = true,
        val submit: Boolean = false,
    ) : HyBrowserCommand {
        override val wireMethod: String = "type"

        override fun toString(): String =
            "Type(tabId=$tabId, ref=$ref, selector=$selector, text=[REDACTED:${text.length}], clearFirst=$clearFirst, submit=$submit)"
    }

    data class Press(
        val tabId: String? = null,
        val key: String,
        val ref: String? = null,
        val selector: String? = null,
    ) : HyBrowserCommand {
        override val wireMethod: String = "press"
    }

    data class Select(
        val tabId: String? = null,
        val ref: String? = null,
        val selector: String? = null,
        val value: String,
    ) : HyBrowserCommand {
        override val wireMethod: String = "select"
    }

    data class Scroll(
        val tabId: String? = null,
        val direction: HyScrollDirection = HyScrollDirection.Down,
        val amountPx: Int = 600,
        val ref: String? = null,
        val selector: String? = null,
    ) : HyBrowserCommand {
        override val wireMethod: String = "scroll"
    }

    data class WaitFor(
        val tabId: String? = null,
        val condition: HyWaitCondition,
    ) : HyBrowserCommand {
        override val wireMethod: String = "wait_for"
    }

    data class EvalJs(
        val tabId: String? = null,
        val script: String,
        val maxResultChars: Int = 16_000,
    ) : HyBrowserCommand {
        override val wireMethod: String = "eval_js"

        override fun toString(): String =
            "EvalJs(tabId=$tabId, scriptLength=${script.length}, maxResultChars=$maxResultChars)"
    }

    data class Screenshot(
        val tabId: String? = null,
        val maxWidth: Int = 1080,
        val maxHeight: Int = 1920,
    ) : HyBrowserCommand {
        override val wireMethod: String = "screenshot"
    }

    data class ExtractArticle(
        val tabId: String? = null,
        val maxChars: Int = HyObservationBudget.DEFAULT_MAX_CHARS_READABLE,
    ) : HyBrowserCommand {
        override val wireMethod: String = "extract_article"
    }
}

/**
 * Uniform result envelope for every `HyBrowser` operation.
 */
data class HyBrowserActionResult<T>(
    val ok: Boolean,
    val backend: HyBrowserBackendKind,
    val value: T? = null,
    val problem: RpcProblemDetails? = null,
    val needsYou: HyNeedsYouEvent? = null,
    val summary: String? = null,
) {
    companion object {
        fun <T> success(
            backend: HyBrowserBackendKind,
            value: T,
            summary: String? = null,
        ): HyBrowserActionResult<T> = HyBrowserActionResult(
            ok = true,
            backend = backend,
            value = value,
            summary = summary,
        )

        fun <T> failure(
            backend: HyBrowserBackendKind,
            problem: RpcProblemDetails,
            needsYou: HyNeedsYouEvent? = null,
        ): HyBrowserActionResult<T> = HyBrowserActionResult(
            ok = false,
            backend = backend,
            problem = problem,
            needsYou = needsYou,
        )
    }
}

/**
 * Common port implemented by each `HyBrowser` tier.
 */
interface HyBrowserPort {
    val backendKind: HyBrowserBackendKind
    val tabsState: StateFlow<List<HyTabInfo>>

    suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo>
    suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>>
    suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot>
    suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String>
    suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String>
    suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String>
    suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String>
    suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String>
    suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String>
    suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String>
    suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult>
    suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot>
    suspend fun shutdown()
}
