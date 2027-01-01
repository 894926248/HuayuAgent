package com.huayu.agent.platform.exec

import com.huayu.agent.bridge.contracts.ExternalBridgeCommand
import com.huayu.agent.bridge.contracts.ExternalBridgeKind
import com.huayu.agent.bridge.contracts.ExternalBridgePort
import com.huayu.agent.bridge.contracts.ExternalBridgeResult
import com.huayu.agent.bridge.contracts.ExternalBridgeStatus

/**
 * Unified `HyExecRouter` dispatching bounded execution requests across:
 * 1. [HyShellBackend] (`RustNative` + `nativeLibraryDir` permissive `.so`)
 * 2. [HySandboxBackend] (`Wasmtime` WASI zero-default-permission sandbox)
 * 3. [HyVmBackend] (Android `AVF / pKVM` probed via `ro.virtualization.supported`)
 * 4. [HyExtBridgeBackend] (optional standalone Appine / Termux fallback)
 */
class HyExecRouter(
    backends: List<HyExecBackend>,
    private val policyResolver: HyExecPolicyResolver = HyExecPolicyResolver { HyExecPolicy() },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val backendMap: Map<HyExecBackendKind, HyExecBackend> =
        backends.associateBy { it.kind }

    suspend fun probeAll(): Map<HyExecBackendKind, HyBackendStatus> =
        backendMap.mapValues { (_, backend) -> backend.probeStatus() }

    suspend fun probe(kind: HyExecBackendKind): HyBackendStatus =
        backendMap[kind]?.probeStatus() ?: HyBackendStatus.Unavailable("BACKEND_NOT_REGISTERED")

    suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        val policy = policyResolver.resolve(request.projectId)
        val candidates = buildCandidateOrder(request, policy)

        for (candidateKind in candidates) {
            if (candidateKind == HyExecBackendKind.HyExtBridge && !policy.allowExternalBridge && request.preferredBackend != HyExecBackendKind.HyExtBridge) {
                continue
            }
            val backend = backendMap[candidateKind] ?: continue
            val status = backend.probeStatus()
            if (status is HyBackendStatus.Available) {
                val raw = backend.execute(request)
                return enforceOutputCap(raw, request.maxOutputBytes)
            }
            if (!request.allowFallback && candidateKind == request.preferredBackend) {
                return HyExecResult(
                    backendUsed = candidateKind,
                    exitCode = 127,
                    stdout = "",
                    stderr = "BACKEND_UNAVAILABLE:${status::class.simpleName}",
                    truncated = false,
                    timedOut = false,
                    durationMs = (clockMs() - startMs).coerceAtLeast(0L),
                )
            }
        }

        return HyExecResult(
            backendUsed = request.preferredBackend ?: policy.preferredOrder.first(),
            exitCode = 127,
            stdout = "",
            stderr = "HYEXEC_NO_AVAILABLE_BACKEND",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )
    }

    fun cancelActive(commandId: String? = null) {
        for (backend in backendMap.values) {
            backend.cancelActive(commandId)
        }
    }

    /**
     * Exposes `HyExecRouter` through the shared `core-bridge/contracts` [ExternalBridgePort]
     * slot (`ExternalBridgeKind.Termux`) so Wave 3 wires `HostBridgePort` without extra glue.
     */
    fun asExternalBridgePort(): ExternalBridgePort = object : ExternalBridgePort {
        override val kind: ExternalBridgeKind = ExternalBridgeKind.Termux

        override suspend fun probeStatus(): ExternalBridgeStatus {
            val statuses = probeAll()
            statuses.values.filterIsInstance<HyBackendStatus.Available>().firstOrNull()?.let {
                return ExternalBridgeStatus.Available(version = it.version)
            }
            if (statuses.values.any { it is HyBackendStatus.PermissionDenied }) {
                val denied = statuses.values.filterIsInstance<HyBackendStatus.PermissionDenied>().first()
                return ExternalBridgeStatus.PermissionDenied(denied.reasonCode)
            }
            if (statuses.values.all { it is HyBackendStatus.NotInstalled }) {
                return ExternalBridgeStatus.NotInstalled
            }
            val reason = statuses.values
                .mapNotNull { status ->
                    when (status) {
                        is HyBackendStatus.Unavailable -> status.reasonCode
                        is HyBackendStatus.Unsupported -> status.reasonCode
                        else -> null
                    }
                }
                .firstOrNull() ?: "HYEXEC_UNAVAILABLE"
            return ExternalBridgeStatus.Unavailable(reason)
        }

        override suspend fun execute(command: ExternalBridgeCommand): ExternalBridgeResult {
            val result = this@HyExecRouter.execute(
                HyExecRequest(
                    command = command.command,
                    args = command.args,
                    workingDir = command.workingDir,
                    commandId = command.commandId,
                    timeoutMs = command.timeoutMs,
                    maxOutputBytes = command.maxOutputBytes,
                ),
            )
            return ExternalBridgeResult(
                exitCode = result.exitCode,
                stdout = result.stdout,
                stderr = result.stderr,
                truncated = result.truncated,
                timedOut = result.timedOut,
                durationMs = result.durationMs,
            )
        }

        override fun cancelActive(commandId: String?) {
            this@HyExecRouter.cancelActive(commandId)
        }
    }

    private fun buildCandidateOrder(
        request: HyExecRequest,
        policy: HyExecPolicy,
    ): List<HyExecBackendKind> {
        val preferred = request.preferredBackend
        if (preferred == null) return policy.preferredOrder
        if (!request.allowFallback) return listOf(preferred)
        return buildList {
            add(preferred)
            for (kind in policy.preferredOrder) {
                if (kind != preferred) add(kind)
            }
        }
    }

    private fun enforceOutputCap(result: HyExecResult, maxOutputBytes: Int): HyExecResult {
        val (stdout, outTruncated) = truncateOutputUtf8(result.stdout, maxOutputBytes)
        val (stderr, errTruncated) = truncateOutputUtf8(result.stderr, maxOutputBytes)
        return if (outTruncated || errTruncated) {
            result.copy(
                stdout = stdout,
                stderr = stderr,
                truncated = true,
            )
        } else {
            result
        }
    }
}
