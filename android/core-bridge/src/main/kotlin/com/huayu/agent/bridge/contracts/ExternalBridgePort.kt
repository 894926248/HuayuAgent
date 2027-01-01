package com.huayu.agent.bridge.contracts

/**
 * Supported thin external execution bridges (zero embedded Ubuntu/proot/script sandboxes).
 */
enum class ExternalBridgeKind {
    Shizuku,
    Termux,
}

/**
 * Availability snapshot reported by an external bridge adapter.
 */
sealed interface ExternalBridgeStatus {
    data class Available(val version: String? = null) : ExternalBridgeStatus
    data object NotInstalled : ExternalBridgeStatus
    data class PermissionDenied(val reasonCode: String? = null) : ExternalBridgeStatus
    data class Unavailable(val reasonCode: String) : ExternalBridgeStatus
}

/**
 * Bounded command payload forwarded to an external bridge with timeout and output caps.
 */
data class ExternalBridgeCommand(
    val kind: ExternalBridgeKind,
    val command: String,
    val args: List<String> = emptyList(),
    val workingDir: String? = null,
    val commandId: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
) {
    init {
        require(command.isNotBlank()) { "command must not be blank" }
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_MAX_OUTPUT_BYTES: Int = 64 * 1024
    }
}

/**
 * Bounded, redacted command result returned from an external bridge.
 */
data class ExternalBridgeResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean,
    val durationMs: Long,
)

/**
 * Thin external bridge port implemented by `platform-shizuku` and `platform-termux` in Wave 2.
 */
interface ExternalBridgePort {
    val kind: ExternalBridgeKind
    suspend fun probeStatus(): ExternalBridgeStatus
    suspend fun execute(command: ExternalBridgeCommand): ExternalBridgeResult
    fun cancelActive(commandId: String? = null)
}
