package com.huayu.agent.bridge.contracts

/**
 * Shared `core-rpc` protocol contract (`HuayuAgent/1`).
 *
 * UI modules, `debug-api`, CLI, and future PC clients MUST communicate exclusively
 * through this contract surface instead of accessing internal tables or state locks.
 */
object HuayuAgentProtocol {
    const val PROTOCOL_ID: String = "HuayuAgent/1"
    const val HEADER_PREFIX: String = "X-HuayuAgent-"
    const val ENV_PREFIX: String = "HUAYUAGENT_"
    const val FORBIDDEN_HTTP_STATUS: Int = 426
}

/**
 * Physical authorization planes matching Rust `huayu_agent_types::AuthzPlane`.
 */
enum class AuthzPlane {
    /** Provider config, credential references, automations, skills, MCP registration, backup/restore. */
    Admin,

    /** Streaming chat, event cursor pulls, worker messages, items, decisions, artifacts, telemetry. */
    Data,

    /** External bridge (Shizuku/Termux) pairing, MCP handshake, and Release debug-api gate unlock. */
    Pair,
}

/**
 * Strict total-order cursor position matching Rust `huayu_agent_events::EventCursor`.
 */
data class EventCursor(
    val scopeId: String,
    val streamIncarnation: Long,
    val commitSeq: Long,
    val batchPos: Long?,
) {
    init {
        require(scopeId.isNotBlank()) { "scopeId must not be blank" }
        require(streamIncarnation >= 0L) { "streamIncarnation must be non-negative" }
        require(commitSeq >= 0L) { "commitSeq must be non-negative" }
        require(batchPos == null || batchPos >= 0L) { "batchPos must be non-negative when present" }
    }
}

/**
 * RFC 9457 ProblemDetails mirror (bidirectional redaction; HTTP 426 forbidden).
 */
data class RpcProblemDetails(
    val typeUri: String,
    val title: String,
    val status: Int,
    val code: String,
    val detail: String,
    val retryable: Boolean,
    val userAction: String? = null,
    val instance: String? = null,
) {
    init {
        require(status in 400..599) { "ProblemDetails status must be a 4xx/5xx HTTP code" }
        require(status != HuayuAgentProtocol.FORBIDDEN_HTTP_STATUS) {
            "HTTP 426 UpgradeRequired is forbidden by HuayuAgent/1 contract"
        }
        require(code.isNotBlank()) { "ProblemDetails code must not be blank" }
    }
}

/**
 * Unified `core-rpc` request envelope.
 */
data class CoreRpcRequest(
    val requestId: String,
    val plane: AuthzPlane,
    val method: String,
    val paramsJson: String = "{}",
    val idempotencyKey: String? = null,
    val cursor: EventCursor? = null,
    val protocol: String = HuayuAgentProtocol.PROTOCOL_ID,
) {
    init {
        require(protocol == HuayuAgentProtocol.PROTOCOL_ID) { "Unsupported protocol: $protocol" }
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        require(method.isNotBlank()) { "method must not be blank" }
        require(idempotencyKey == null || idempotencyKey.length <= 128) {
            "idempotencyKey length must be <= 128"
        }
    }
}

/**
 * Unified `core-rpc` response envelope.
 */
data class CoreRpcResponse(
    val requestId: String,
    val ok: Boolean,
    val resultJson: String? = null,
    val problem: RpcProblemDetails? = null,
    val nextCursor: EventCursor? = null,
    val protocol: String = HuayuAgentProtocol.PROTOCOL_ID,
) {
    init {
        require(protocol == HuayuAgentProtocol.PROTOCOL_ID) { "Unsupported protocol: $protocol" }
        require(ok || problem != null) { "Failed CoreRpcResponse must carry a ProblemDetails payload" }
    }
}

/**
 * Push callback matching Rust UniFFI `EventStreamListener`.
 */
interface CoreEventListener {
    fun onEventsJson(batchJson: String)
    fun onStreamClosed(reasonJson: String)
}

/**
 * Handle returned by [CoreRpcClient.subscribeEvents] for deterministic teardown.
 */
interface EventStreamSubscription {
    val subscriptionId: Long
    fun cancel()
}

/**
 * Primary Kotlin contract for the `core-rpc` engine façade.
 * Zero `.so` / UniFFI dependencies live in this package; Wave 3 binds the native implementation.
 */
interface CoreRpcClient {
    suspend fun call(request: CoreRpcRequest): CoreRpcResponse
    suspend fun callRawJson(requestJson: String): String
    fun subscribeEvents(
        scopeId: String,
        cursorJson: String?,
        listener: CoreEventListener,
    ): EventStreamSubscription
    suspend fun shutdown()
}
