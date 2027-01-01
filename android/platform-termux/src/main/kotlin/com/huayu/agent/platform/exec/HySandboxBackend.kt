package com.huayu.agent.platform.exec

/**
 * Capability-based `Wasmtime` WASI sandbox specification.
 *
 * Defaults strictly to zero permissions: empty filesystem preopens, no network access,
 * no host env inheritance, and mandatory positive fuel/memory ceilings.
 */
data class HyWasmSandboxSpec(
    val fuelLimit: Long = DEFAULT_FUEL_LIMIT,
    val maxMemoryBytes: Long = DEFAULT_MAX_MEMORY_BYTES,
    val allowNetwork: Boolean = false,
    val readOnlyPreopens: List<String> = emptyList(),
    val allowedEnvKeys: Set<String> = emptySet(),
) {
    init {
        require(fuelLimit > 0L) { "HyWasmSandboxSpec fuelLimit must be positive" }
        require(maxMemoryBytes > 0L) { "HyWasmSandboxSpec maxMemoryBytes must be positive" }
        require(readOnlyPreopens.none { it.contains("..") || it.contains('\u0000') }) {
            "HyWasmSandboxSpec preopens must not contain '..' or NUL"
        }
    }

    companion object {
        const val DEFAULT_FUEL_LIMIT: Long = 10_000_000L
        const val DEFAULT_MAX_MEMORY_BYTES: Long = 64L * 1024L * 1024L
    }
}

/**
 * Injectable runtime delegate for executing WASI modules inside `Wasmtime`.
 */
interface HyWasmRunner {
    suspend fun probeVersion(): String?
    suspend fun runModule(
        request: HyExecRequest,
        spec: HyWasmSandboxSpec,
    ): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * `HySandbox` backend implementing the zero-default-permission `Wasmtime` WASI contract.
 */
class HySandboxBackend(
    private val defaultSpec: HyWasmSandboxSpec = HyWasmSandboxSpec(),
    private val wasmRunner: HyWasmRunner? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    override val kind: HyExecBackendKind = HyExecBackendKind.HySandbox

    override suspend fun probeStatus(): HyBackendStatus {
        val runner = wasmRunner ?: return HyBackendStatus.Unavailable("HYSANDBOX_WASMTIME_UNBOUND")
        val version = runCatching { runner.probeVersion() }.getOrNull()
        return if (version.isNullOrBlank()) {
            HyBackendStatus.Unavailable("HYSANDBOX_WASMTIME_NOT_READY")
        } else {
            HyBackendStatus.Available(
                version = version,
                detail = "fuel=${defaultSpec.fuelLimit},mem=${defaultSpec.maxMemoryBytes}",
            )
        }
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        val runner = wasmRunner ?: return HyExecResult(
            backendUsed = kind,
            exitCode = 127,
            stdout = "",
            stderr = "HYSANDBOX_WASMTIME_UNBOUND",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )
        return runner.runModule(request, defaultSpec)
    }

    override fun cancelActive(commandId: String?) {
        wasmRunner?.cancelActive(commandId)
    }
}
