package com.huayu.agent.platform.exec

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Capability-based `Wasmtime` WASI sandbox specification.
 *
 * Defaults strictly to zero permissions: empty filesystem preopens, no network access,
 * no host clock/random access, no host env inheritance, and mandatory bounded
 * fuel, memory, and timeout ceilings.
 */
data class HyWasmSandboxSpec(
    val fuelLimit: Long = DEFAULT_FUEL_LIMIT,
    val maxMemoryBytes: Long = DEFAULT_MAX_MEMORY_BYTES,
    val maxTimeoutMs: Long = DEFAULT_MAX_TIMEOUT_MS,
    val allowNetwork: Boolean = false,
    val allowClock: Boolean = false,
    val allowRandom: Boolean = false,
    val readOnlyPreopens: List<String> = emptyList(),
    val allowedEnvKeys: Set<String> = emptySet(),
) {
    init {
        require(fuelLimit in 1L..MAX_FUEL_LIMIT) {
            "HyWasmSandboxSpec fuelLimit must be within 1..$MAX_FUEL_LIMIT"
        }
        require(maxMemoryBytes in 1L..MAX_MEMORY_BYTES) {
            "HyWasmSandboxSpec maxMemoryBytes must be within 1..$MAX_MEMORY_BYTES"
        }
        require(maxTimeoutMs in 1L..MAX_TIMEOUT_MS) {
            "HyWasmSandboxSpec maxTimeoutMs must be within 1..$MAX_TIMEOUT_MS"
        }
        for (preopen in readOnlyPreopens) {
            validatePreopen(preopen)
        }
        for (key in allowedEnvKeys) {
            validateEnvKey(key)
        }
    }

    /** Returns true when no capability beyond pure compute has been granted. */
    fun isDefaultDeny(): Boolean =
        !allowNetwork &&
            !allowClock &&
            !allowRandom &&
            readOnlyPreopens.isEmpty() &&
            allowedEnvKeys.isEmpty()

    /**
     * Checks whether [workingDir] falls within one of the explicitly granted [readOnlyPreopens].
     * Always returns false when [readOnlyPreopens] is empty (default-deny).
     */
    fun isWorkingDirAllowed(workingDir: String): Boolean {
        if (readOnlyPreopens.isEmpty()) return false
        val normalized = normalizePath(workingDir) ?: return false
        return readOnlyPreopens.any { preopen ->
            val allowedRoot = normalizePath(preopen) ?: return@any false
            normalized == allowedRoot || normalized.startsWith("$allowedRoot/")
        }
    }

    companion object {
        const val DEFAULT_FUEL_LIMIT: Long = 10_000_000L
        const val MAX_FUEL_LIMIT: Long = 1_000_000_000L
        const val DEFAULT_MAX_MEMORY_BYTES: Long = 64L * 1024L * 1024L
        const val MAX_MEMORY_BYTES: Long = 512L * 1024L * 1024L
        const val DEFAULT_MAX_TIMEOUT_MS: Long = 30_000L
        const val MAX_TIMEOUT_MS: Long = 5L * 60_000L

        private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val FORBIDDEN_ENV_KEYS = setOf(
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "LD_AUDIT",
            "IFS",
            "BASH_ENV",
            "ENV",
        )
        private val FORBIDDEN_PREOPEN_PREFIXES = listOf(
            "/proc",
            "/sys",
            "/dev",
            "/system",
            "/vendor",
        )

        private fun validatePreopen(preopen: String) {
            require(preopen.isNotBlank()) { "HyWasmSandboxSpec preopen must not be blank" }
            require(!preopen.contains('\u0000') && !preopen.contains('\\')) {
                "HyWasmSandboxSpec preopen contains forbidden characters"
            }
            val segments = preopen.split('/')
            require(segments.none { it == ".." }) {
                "HyWasmSandboxSpec preopen must not contain '..'"
            }
            val normalized = normalizePath(preopen)
                ?: throw IllegalArgumentException("HyWasmSandboxSpec preopen is invalid")
            require(
                FORBIDDEN_PREOPEN_PREFIXES.none { prefix ->
                    normalized == prefix || normalized.startsWith("$prefix/")
                },
            ) {
                "HyWasmSandboxSpec preopen '$preopen' targets a restricted system path"
            }
        }

        private fun validateEnvKey(key: String) {
            require(ENV_KEY_REGEX.matches(key)) {
                "HyWasmSandboxSpec env key '$key' is invalid"
            }
            require(key.uppercase() !in FORBIDDEN_ENV_KEYS) {
                "HyWasmSandboxSpec env key '$key' is forbidden"
            }
        }

        private fun normalizePath(path: String): String? {
            if (path.isBlank() || path.contains('\u0000') || path.contains('\\')) return null
            val segments = path.split('/')
            if (segments.any { it == ".." }) return null
            val cleaned = segments.filter { it.isNotEmpty() && it != "." }
            if (cleaned.isEmpty()) return if (path.startsWith('/')) "/" else null
            val prefix = if (path.startsWith('/')) "/" else ""
            return prefix + cleaned.joinToString("/")
        }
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
 * `HySandbox` backend implementing the zero-default-permission `Wasmtime` WASI contract
 * with enforced request validation, capability checks, and runtime timeout ceiling.
 */
class HySandboxBackend(
    private val defaultSpec: HyWasmSandboxSpec = HyWasmSandboxSpec(),
    private val wasmRunner: HyWasmRunner? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    override val kind: HyExecBackendKind = HyExecBackendKind.HySandbox

    override suspend fun probeStatus(): HyBackendStatus {
        val runner = wasmRunner ?: return HyBackendStatus.Unavailable("HYSANDBOX_WASMTIME_UNBOUND")
        val version = try {
            runner.probeVersion()
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            null
        }
        return if (version.isNullOrBlank()) {
            HyBackendStatus.Unavailable("HYSANDBOX_WASMTIME_NOT_READY")
        } else {
            HyBackendStatus.Available(
                version = version,
                detail = "fuel=${defaultSpec.fuelLimit},mem=${defaultSpec.maxMemoryBytes}," +
                    "timeout=${defaultSpec.maxTimeoutMs},net=${defaultSpec.allowNetwork}",
            )
        }
    }

    /**
     * Validates [request] against [defaultSpec]'s default-deny capability boundaries.
     * Returns null when valid, or a machine-readable rejection reason code.
     */
    fun validateRequest(request: HyExecRequest, spec: HyWasmSandboxSpec = defaultSpec): String? {
        if (request.command.contains('\u0000') ||
            request.command.contains("..") ||
            request.command.contains('\r') ||
            request.command.contains('\n')
        ) {
            return "HYSANDBOX_INVALID_REQUEST"
        }
        if (request.args.any { it.contains('\u0000') }) {
            return "HYSANDBOX_INVALID_REQUEST"
        }
        val workDir = request.workingDir
        if (workDir != null) {
            if (workDir.contains('\u0000') || workDir.contains('\\') || workDir.split('/').any { it == ".." }) {
                return "HYSANDBOX_WORKDIR_REJECTED"
            }
            if (!spec.isWorkingDirAllowed(workDir)) {
                return "HYSANDBOX_CAPABILITY_DENIED"
            }
        }
        return null
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        val rejection = validateRequest(request, defaultSpec)
        if (rejection != null) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = rejection,
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }

        val runner = wasmRunner ?: return HyExecResult(
            backendUsed = kind,
            exitCode = 127,
            stdout = "",
            stderr = "HYSANDBOX_WASMTIME_UNBOUND",
            truncated = false,
            timedOut = false,
            durationMs = elapsed(startMs),
        )

        val effectiveTimeoutMs = minOf(request.timeoutMs, defaultSpec.maxTimeoutMs)
        val effectiveRequest = if (effectiveTimeoutMs == request.timeoutMs) {
            request
        } else {
            request.copy(timeoutMs = effectiveTimeoutMs)
        }

        return try {
            val result = withTimeoutOrNull(effectiveTimeoutMs) {
                runner.runModule(effectiveRequest, defaultSpec)
            }
            result ?: run {
                runCatching { runner.cancelActive(request.commandId) }
                HyExecResult(
                    backendUsed = kind,
                    exitCode = 124,
                    stdout = "",
                    stderr = "HYSANDBOX_TIMEOUT",
                    truncated = false,
                    timedOut = true,
                    durationMs = elapsed(startMs),
                )
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = "HYSANDBOX_EXEC_ERROR",
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }
    }

    override fun cancelActive(commandId: String?) {
        wasmRunner?.cancelActive(commandId)
    }

    private fun elapsed(startMs: Long): Long = (clockMs() - startMs).coerceAtLeast(0L)
}
