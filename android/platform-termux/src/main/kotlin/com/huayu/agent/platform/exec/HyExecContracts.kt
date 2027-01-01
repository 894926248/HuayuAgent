package com.huayu.agent.platform.exec

/**
 * Execution backend tier routed by [HyExecRouter].
 */
enum class HyExecBackendKind {
    /** Built-in RustNative hooks and permissive `.so` tools under `nativeLibraryDir`. */
    HyShell,

    /** Capability-based `Wasmtime` WASI sandbox (default zero permissions + fuel/memory caps). */
    HySandbox,

    /** Android native `AVF / pKVM` (`crosvm` + `HyRuntime`) hardware-isolated VM. */
    HyVm,

    /** Optional external Appine / Termux bridge (zero embedded source, zero AGPL). */
    HyExtBridge,
}

/**
 * Availability snapshot reported by a single [HyExecBackend].
 */
sealed interface HyBackendStatus {
    data class Available(
        val version: String? = null,
        val detail: String? = null,
    ) : HyBackendStatus

    data object NotInstalled : HyBackendStatus
    data class PermissionDenied(val reasonCode: String) : HyBackendStatus
    data class Unsupported(val reasonCode: String) : HyBackendStatus
    data class Unavailable(val reasonCode: String) : HyBackendStatus
}

/**
 * Bounded execution request dispatched through [HyExecRouter].
 */
data class HyExecRequest(
    val command: String,
    val args: List<String> = emptyList(),
    val workingDir: String? = null,
    val projectId: String? = null,
    val preferredBackend: HyExecBackendKind? = null,
    val allowFallback: Boolean = true,
    val commandId: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
) {
    init {
        require(command.isNotBlank()) { "HyExecRequest command must not be blank" }
        require(timeoutMs > 0L) { "HyExecRequest timeoutMs must be positive" }
        require(maxOutputBytes > 0) { "HyExecRequest maxOutputBytes must be positive" }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_MAX_OUTPUT_BYTES: Int = 64 * 1024
    }
}

/**
 * Bounded, redacted execution outcome returned by [HyExecRouter].
 */
data class HyExecResult(
    val backendUsed: HyExecBackendKind,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean,
    val durationMs: Long,
)

/**
 * Policy governing backend selection (`global default -> optional project override`).
 */
data class HyExecPolicy(
    val preferredOrder: List<HyExecBackendKind> = DEFAULT_ORDER,
    val allowExternalBridge: Boolean = false,
) {
    init {
        require(preferredOrder.isNotEmpty()) { "preferredOrder must not be empty" }
    }

    companion object {
        val DEFAULT_ORDER: List<HyExecBackendKind> = listOf(
            HyExecBackendKind.HyShell,
            HyExecBackendKind.HySandbox,
            HyExecBackendKind.HyVm,
            HyExecBackendKind.HyExtBridge,
        )
    }
}

/**
 * Resolves the effective [HyExecPolicy] for a given project id.
 */
fun interface HyExecPolicyResolver {
    fun resolve(projectId: String?): HyExecPolicy
}

/**
 * Single pluggable backend contract registered with [HyExecRouter].
 */
interface HyExecBackend {
    val kind: HyExecBackendKind
    suspend fun probeStatus(): HyBackendStatus
    suspend fun execute(request: HyExecRequest): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * Truncates UTF-8 text strictly within [maxBytes] without splitting surrogate pairs.
 */
internal fun truncateOutputUtf8(raw: String, maxBytes: Int): Pair<String, Boolean> {
    val bytes = raw.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return raw to false
    var end = maxBytes
    // Walk back while pointing at a UTF-8 continuation byte (0b10xxxxxx).
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    return String(bytes, 0, end, Charsets.UTF_8) to true
}
