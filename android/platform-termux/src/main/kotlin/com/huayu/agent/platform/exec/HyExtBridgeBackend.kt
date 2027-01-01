package com.huayu.agent.platform.exec

/**
 * Supported optional external execution bridge hosts (zero source mixing, zero AGPL).
 */
enum class HyExternalHostKind {
    Appine,
    Termux,
}

/**
 * Injectable delegate communicating with an optional standalone Appine or Termux app.
 *
 * `platform-termux` keeps strictly zero embedded external source code and zero copyleft
 * dependencies; hosts are probed and invoked solely across documented IPC boundaries.
 */
interface HyExternalRunner {
    val hostKind: HyExternalHostKind
    suspend fun probeStatus(): HyBackendStatus
    suspend fun execute(request: HyExecRequest): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * `HyExtBridge` backend wrapping optional standalone Appine / Termux execution fallbacks.
 */
class HyExtBridgeBackend(
    private val runners: List<HyExternalRunner> = emptyList(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    override val kind: HyExecBackendKind = HyExecBackendKind.HyExtBridge

    override suspend fun probeStatus(): HyBackendStatus {
        if (runners.isEmpty()) return HyBackendStatus.NotInstalled
        var lastUnavailable: HyBackendStatus? = null
        for (runner in runners) {
            when (val status = runner.probeStatus()) {
                is HyBackendStatus.Available -> return status
                is HyBackendStatus.PermissionDenied -> lastUnavailable = status
                is HyBackendStatus.Unavailable -> lastUnavailable = lastUnavailable ?: status
                is HyBackendStatus.Unsupported -> lastUnavailable = lastUnavailable ?: status
                HyBackendStatus.NotInstalled -> Unit
            }
        }
        return lastUnavailable ?: HyBackendStatus.NotInstalled
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        if (runners.isEmpty()) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 127,
                stdout = "",
                stderr = "HYEXTBRIDGE_NOT_INSTALLED",
                truncated = false,
                timedOut = false,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
            )
        }

        for (runner in runners) {
            if (runner.probeStatus() is HyBackendStatus.Available) {
                return runner.execute(request)
            }
        }

        return HyExecResult(
            backendUsed = kind,
            exitCode = 126,
            stdout = "",
            stderr = "HYEXTBRIDGE_UNAVAILABLE",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )
    }

    override fun cancelActive(commandId: String?) {
        for (runner in runners) {
            runner.cancelActive(commandId)
        }
    }
}
