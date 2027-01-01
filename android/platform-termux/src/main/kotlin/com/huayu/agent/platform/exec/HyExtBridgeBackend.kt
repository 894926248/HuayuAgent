package com.huayu.agent.platform.exec

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CancellationException

/**
 * Supported optional external execution bridge hosts (zero source mixing, zero AGPL).
 */
enum class HyExternalHostKind(val packageName: String) {
    Appine(HyExtBridgeBackend.PACKAGE_APPINE),
    Termux(HyExtBridgeBackend.PACKAGE_TERMUX),
}

/**
 * Read-only availability probe checking whether standalone external apps are installed
 * and permitted via documented Android IPC boundaries (zero source coupling, zero AGPL).
 */
interface HyExternalHostProbe {
    fun probe(hostKind: HyExternalHostKind): HyBackendStatus
}

/**
 * Pure-JVM-injectable host availability probe checking installation, enabled state,
 * and required IPC permission for external Appine / Termux apps.
 */
class PackageManagerHostProbe(
    private val isPackageInstalled: (String) -> Boolean,
    private val isPackageEnabled: (String) -> Boolean = { true },
    private val hasPermission: (String) -> Boolean = { true },
) : HyExternalHostProbe {

    constructor(context: Context) : this(
        isPackageInstalled = { pkg -> checkPackageInstalled(context, pkg) },
        isPackageEnabled = { pkg -> checkPackageEnabled(context, pkg) },
        hasPermission = { permission -> checkPermissionGranted(context, permission) },
    )

    override fun probe(hostKind: HyExternalHostKind): HyBackendStatus {
        val pkg = hostKind.packageName
        val installed = runCatching { isPackageInstalled(pkg) }.getOrDefault(false)
        if (!installed) {
            return HyBackendStatus.NotInstalled
        }
        val enabled = runCatching { isPackageEnabled(pkg) }.getOrDefault(false)
        if (!enabled) {
            return HyBackendStatus.Unavailable(REASON_HOST_DISABLED)
        }
        if (hostKind == HyExternalHostKind.Termux) {
            val granted = runCatching {
                hasPermission(HyExtBridgeBackend.PERMISSION_TERMUX_RUN_COMMAND)
            }.getOrDefault(false)
            if (!granted) {
                return HyBackendStatus.PermissionDenied(REASON_TERMUX_PERMISSION_DENIED)
            }
        }
        return HyBackendStatus.Available(
            version = "ext-ipc/1",
            detail = "host=${hostKind.name.lowercase()},pkg=$pkg",
        )
    }

    companion object {
        const val REASON_HOST_DISABLED: String = "HYEXTBRIDGE_HOST_DISABLED"
        const val REASON_TERMUX_PERMISSION_DENIED: String = "HYEXTBRIDGE_TERMUX_PERMISSION_DENIED"

        private fun checkPackageInstalled(context: Context, pkg: String): Boolean = try {
            context.packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }

        private fun checkPackageEnabled(context: Context, pkg: String): Boolean = try {
            context.packageManager.getApplicationInfo(pkg, 0).enabled
        } catch (_: Throwable) {
            false
        }

        private fun checkPermissionGranted(context: Context, permission: String): Boolean = try {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }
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
    private val hostProbe: HyExternalHostProbe? = null,
) : HyExecBackend {

    constructor(
        context: Context,
        runners: List<HyExternalRunner> = emptyList(),
        clockMs: () -> Long = System::currentTimeMillis,
    ) : this(
        runners = runners,
        clockMs = clockMs,
        hostProbe = PackageManagerHostProbe(context.applicationContext),
    )

    override val kind: HyExecBackendKind = HyExecBackendKind.HyExtBridge

    /**
     * Probes every known external host kind via attached runners and optional [hostProbe].
     */
    suspend fun probeHosts(): Map<HyExternalHostKind, HyBackendStatus> {
        val result = LinkedHashMap<HyExternalHostKind, HyBackendStatus>()
        val probe = hostProbe
        for (hostKind in HyExternalHostKind.entries) {
            val runner = runners.firstOrNull { it.hostKind == hostKind }
            if (runner != null) {
                result[hostKind] = safeProbeRunner(runner)
            } else if (probe != null) {
                val hostStatus = try {
                    probe.probe(hostKind)
                } catch (_: Exception) {
                    HyBackendStatus.Unavailable(REASON_PROBE_ERROR)
                }
                result[hostKind] = when (hostStatus) {
                    is HyBackendStatus.Available -> HyBackendStatus.Unavailable(REASON_RUNNER_UNBOUND)
                    else -> hostStatus
                }
            } else {
                result[hostKind] = HyBackendStatus.NotInstalled
            }
        }
        return result
    }

    override suspend fun probeStatus(): HyBackendStatus {
        val statuses = buildList {
            for (runner in runners) {
                add(safeProbeRunner(runner))
            }
            val probe = hostProbe
            if (runners.isEmpty() && probe != null) {
                for (hostKind in HyExternalHostKind.entries) {
                    val hostStatus = try {
                        probe.probe(hostKind)
                    } catch (_: Exception) {
                        HyBackendStatus.Unavailable(REASON_PROBE_ERROR)
                    }
                    add(
                        if (hostStatus is HyBackendStatus.Available) {
                            HyBackendStatus.Unavailable(REASON_RUNNER_UNBOUND)
                        } else {
                            hostStatus
                        },
                    )
                }
            }
        }

        if (statuses.isEmpty()) return HyBackendStatus.NotInstalled

        statuses.firstOrNull { it is HyBackendStatus.Available }?.let { return it }
        statuses.firstOrNull { it is HyBackendStatus.PermissionDenied }?.let { return it }
        statuses.firstOrNull { it is HyBackendStatus.Unavailable }?.let { return it }
        statuses.firstOrNull { it is HyBackendStatus.Unsupported }?.let { return it }
        return HyBackendStatus.NotInstalled
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        if (containsNulByte(request)) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = REASON_INVALID_REQUEST,
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }
        if (runners.isEmpty()) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 127,
                stdout = "",
                stderr = "HYEXTBRIDGE_NOT_INSTALLED",
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }

        for (runner in runners) {
            if (safeProbeRunner(runner) is HyBackendStatus.Available) {
                return try {
                    runner.execute(request)
                } catch (exc: CancellationException) {
                    throw exc
                } catch (_: Exception) {
                    HyExecResult(
                        backendUsed = kind,
                        exitCode = 126,
                        stdout = "",
                        stderr = REASON_EXEC_ERROR,
                        truncated = false,
                        timedOut = false,
                        durationMs = elapsed(startMs),
                    )
                }
            }
        }

        return HyExecResult(
            backendUsed = kind,
            exitCode = 126,
            stdout = "",
            stderr = "HYEXTBRIDGE_UNAVAILABLE",
            truncated = false,
            timedOut = false,
            durationMs = elapsed(startMs),
        )
    }

    override fun cancelActive(commandId: String?) {
        for (runner in runners) {
            runCatching { runner.cancelActive(commandId) }
        }
    }

    private suspend fun safeProbeRunner(runner: HyExternalRunner): HyBackendStatus = try {
        runner.probeStatus()
    } catch (exc: CancellationException) {
        throw exc
    } catch (_: Exception) {
        HyBackendStatus.Unavailable(REASON_PROBE_ERROR)
    }

    private fun containsNulByte(request: HyExecRequest): Boolean {
        if (request.command.contains('\u0000')) return true
        if (request.workingDir?.contains('\u0000') == true) return true
        return request.args.any { it.contains('\u0000') }
    }

    private fun elapsed(startMs: Long): Long = (clockMs() - startMs).coerceAtLeast(0L)

    companion object {
        const val PACKAGE_TERMUX: String = "com.termux"
        const val PACKAGE_APPINE: String = "com.appine.app"
        const val PERMISSION_TERMUX_RUN_COMMAND: String = "com.termux.permission.RUN_COMMAND"

        const val REASON_PROBE_ERROR: String = "HYEXTBRIDGE_PROBE_ERROR"
        const val REASON_EXEC_ERROR: String = "HYEXTBRIDGE_EXEC_ERROR"
        const val REASON_RUNNER_UNBOUND: String = "HYEXTBRIDGE_RUNNER_UNBOUND"
        const val REASON_INVALID_REQUEST: String = "HYEXTBRIDGE_INVALID_REQUEST"
    }
}
