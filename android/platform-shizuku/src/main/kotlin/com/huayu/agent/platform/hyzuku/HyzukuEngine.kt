package com.huayu.agent.platform.hyzuku

import android.content.Context
import com.huayu.agent.bridge.contracts.ExternalBridgeCommand
import com.huayu.agent.bridge.contracts.ExternalBridgeKind
import com.huayu.agent.bridge.contracts.ExternalBridgePort
import com.huayu.agent.bridge.contracts.ExternalBridgeResult
import com.huayu.agent.bridge.contracts.ExternalBridgeStatus

/**
 * Built-in `Hyzuku` dual-mode rootless privilege engine.
 *
 * Unifies:
 * 1. Wireless Debugging `uid=2000` TLS pairing client & state machine.
 * 2. Official Android `DevicePolicyManager` Device Owner ([HyAdminReceiver]).
 *
 * Never probes for external third-party privilege apps and carries zero copyleft code.
 * Persists global-default + project-override authorization records via [HyzukuGrantStore]
 * backed by `core-bridge/contracts`.
 */
class HyzukuEngine(
    private val deviceOwnerController: HyDeviceOwnerController,
    private val pairingClient: WirelessAdbPairingClient = UnboundWirelessAdbPairingClient(),
    private val grantStore: HyzukuGrantStore? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : PrivilegePort {

    constructor(
        context: Context,
        pairingClient: WirelessAdbPairingClient = UnboundWirelessAdbPairingClient(),
        grantStore: HyzukuGrantStore? = null,
    ) : this(
        deviceOwnerController = HyDeviceOwnerController(context.applicationContext),
        pairingClient = pairingClient,
        grantStore = grantStore,
    )

    override suspend fun querySnapshot(projectId: String?): PrivilegeSnapshot {
        val deviceOwner = deviceOwnerController.queryStatus()
        val wireless = pairingClient.currentState()
        val remembered = grantStore?.resolveEffective(projectId)
        val activeMode = resolveActiveMode(
            preferred = remembered?.preferredMode,
            deviceOwner = deviceOwner,
            wireless = wireless,
        )
        return PrivilegeSnapshot(
            activeMode = activeMode,
            wirelessState = wireless,
            deviceOwnerStatus = deviceOwner,
            rememberedGrant = remembered,
        )
    }

    override suspend fun pairWireless(
        request: WirelessPairingRequest,
        projectId: String?,
    ): WirelessPairingState {
        val state = try {
            pairingClient.pair(request)
        } finally {
            request.clearPairingCode()
        }
        if (state is WirelessPairingState.Paired && grantStore != null) {
            grantStore.save(
                HyzukuGrantRecord(
                    projectId = projectId,
                    preferredMode = PrivilegeMode.WirelessAdb,
                    granted = true,
                    keyRef = state.keyRef,
                    updatedAtMs = clockMs(),
                ),
            )
        }
        return state
    }

    override suspend fun execute(request: PrivilegeExecRequest): PrivilegeExecResult {
        val snapshot = querySnapshot(request.projectId)
        if (snapshot.rememberedGrant != null && !snapshot.rememberedGrant.granted) {
            return PrivilegeExecResult(
                modeUsed = null,
                exitCode = 126,
                stdout = "",
                stderr = "HYZUKU_GRANT_REVOKED",
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        val effectiveMode = resolveActiveMode(
            preferred = request.preferredMode ?: snapshot.rememberedGrant?.preferredMode,
            deviceOwner = snapshot.deviceOwnerStatus,
            wireless = snapshot.wirelessState,
        ) ?: return PrivilegeExecResult(
            modeUsed = null,
            exitCode = 127,
            stdout = "",
            stderr = "HYZUKU_PRIVILEGE_UNAVAILABLE",
            truncated = false,
            timedOut = false,
            durationMs = 0L,
        )

        return when (effectiveMode) {
            PrivilegeMode.WirelessAdb -> {
                val outcome = pairingClient.executeShell(
                    command = request.command,
                    args = request.args,
                    timeoutMs = request.timeoutMs,
                    maxOutputBytes = request.maxOutputBytes,
                )
                PrivilegeExecResult(
                    modeUsed = PrivilegeMode.WirelessAdb,
                    exitCode = outcome.exitCode,
                    stdout = outcome.stdout,
                    stderr = outcome.stderr,
                    truncated = outcome.truncated,
                    timedOut = outcome.timedOut,
                    durationMs = outcome.durationMs,
                )
            }

            PrivilegeMode.DeviceOwner -> {
                executeDeviceOwnerCommand(request)
            }
        }
    }

    override suspend fun rememberGrant(record: HyzukuGrantRecord): Boolean =
        grantStore?.save(record) ?: false

    override suspend fun revokeGrant(projectId: String?): Boolean {
        val cleared = grantStore?.clear(projectId) ?: true
        if (projectId == null) {
            pairingClient.disconnect()
        }
        return cleared
    }

    override fun cancelActive(commandId: String?) {
        pairingClient.cancelActive(commandId)
    }

    /**
     * Exposes `Hyzuku` through the shared `core-bridge/contracts` [ExternalBridgePort]
     * slot (`ExternalBridgeKind.Shizuku`) so Wave 3 can wire `HostBridgePort` seamlessly.
     */
    fun asExternalBridgePort(): ExternalBridgePort = object : ExternalBridgePort {
        override val kind: ExternalBridgeKind = ExternalBridgeKind.Shizuku

        override suspend fun probeStatus(): ExternalBridgeStatus {
            val snapshot = querySnapshot()
            return when {
                snapshot.rememberedGrant?.granted == false ->
                    ExternalBridgeStatus.PermissionDenied("HYZUKU_GRANT_REVOKED")

                snapshot.deviceOwnerStatus.isDeviceOwner ->
                    ExternalBridgeStatus.Available(version = "hyzuku-device-owner/1")

                snapshot.wirelessState is WirelessPairingState.Paired ->
                    ExternalBridgeStatus.Available(
                        version = snapshot.wirelessState.transportVersion ?: "hyzuku-wireless-adb/1",
                    )

                snapshot.wirelessState is WirelessPairingState.Failed ->
                    ExternalBridgeStatus.Unavailable(snapshot.wirelessState.reasonCode)

                else ->
                    ExternalBridgeStatus.Unavailable("HYZUKU_NOT_PAIRED")
            }
        }

        override suspend fun execute(command: ExternalBridgeCommand): ExternalBridgeResult {
            val outcome = this@HyzukuEngine.execute(
                PrivilegeExecRequest(
                    command = command.command,
                    args = command.args,
                    timeoutMs = command.timeoutMs,
                    maxOutputBytes = command.maxOutputBytes,
                ),
            )
            return ExternalBridgeResult(
                exitCode = outcome.exitCode,
                stdout = outcome.stdout,
                stderr = outcome.stderr,
                truncated = outcome.truncated,
                timedOut = outcome.timedOut,
                durationMs = outcome.durationMs,
            )
        }

        override fun cancelActive(commandId: String?) {
            this@HyzukuEngine.cancelActive(commandId)
        }
    }

    private fun executeDeviceOwnerCommand(request: PrivilegeExecRequest): PrivilegeExecResult {
        val startMs = clockMs()
        return when (request.command) {
            CMD_DPM_GRANT_PERMISSION -> {
                if (request.args.size != 2) {
                    return invalidArgsResult(PrivilegeMode.DeviceOwner, startMs)
                }
                val ok = deviceOwnerController.setRuntimePermissionGranted(
                    targetPackage = request.args[0],
                    permission = request.args[1],
                    granted = true,
                )
                policyOutcome(ok, startMs)
            }

            CMD_DPM_REVOKE_PERMISSION -> {
                if (request.args.size != 2) {
                    return invalidArgsResult(PrivilegeMode.DeviceOwner, startMs)
                }
                val ok = deviceOwnerController.setRuntimePermissionGranted(
                    targetPackage = request.args[0],
                    permission = request.args[1],
                    granted = false,
                )
                policyOutcome(ok, startMs)
            }

            CMD_DPM_IS_SUSPENDED -> {
                if (request.args.size != 1) {
                    return invalidArgsResult(PrivilegeMode.DeviceOwner, startMs)
                }
                val suspended = deviceOwnerController.isPackageSuspended(request.args[0])
                PrivilegeExecResult(
                    modeUsed = PrivilegeMode.DeviceOwner,
                    exitCode = 0,
                    stdout = suspended.toString(),
                    stderr = "",
                    truncated = false,
                    timedOut = false,
                    durationMs = (clockMs() - startMs).coerceAtLeast(0L),
                )
            }

            else -> PrivilegeExecResult(
                modeUsed = PrivilegeMode.DeviceOwner,
                exitCode = 126,
                stdout = "",
                stderr = "DEVICE_OWNER_UNSUPPORTED_OP",
                truncated = false,
                timedOut = false,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
            )
        }
    }

    private fun policyOutcome(ok: Boolean, startMs: Long): PrivilegeExecResult =
        PrivilegeExecResult(
            modeUsed = PrivilegeMode.DeviceOwner,
            exitCode = if (ok) 0 else 1,
            stdout = if (ok) "ok" else "",
            stderr = if (ok) "" else "DEVICE_OWNER_OP_REJECTED",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )

    private fun invalidArgsResult(mode: PrivilegeMode, startMs: Long): PrivilegeExecResult =
        PrivilegeExecResult(
            modeUsed = mode,
            exitCode = 2,
            stdout = "",
            stderr = "INVALID_ARGUMENTS",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )

    private fun resolveActiveMode(
        preferred: PrivilegeMode?,
        deviceOwner: DeviceOwnerStatus,
        wireless: WirelessPairingState,
    ): PrivilegeMode? {
        val wirelessReady = wireless is WirelessPairingState.Paired
        val ownerReady = deviceOwner.isDeviceOwner
        return when (preferred) {
            PrivilegeMode.DeviceOwner -> when {
                ownerReady -> PrivilegeMode.DeviceOwner
                wirelessReady -> PrivilegeMode.WirelessAdb
                else -> null
            }

            PrivilegeMode.WirelessAdb -> when {
                wirelessReady -> PrivilegeMode.WirelessAdb
                ownerReady -> PrivilegeMode.DeviceOwner
                else -> null
            }

            null -> when {
                ownerReady -> PrivilegeMode.DeviceOwner
                wirelessReady -> PrivilegeMode.WirelessAdb
                else -> null
            }
        }
    }

    companion object {
        const val CMD_DPM_GRANT_PERMISSION: String = "dpm.permission.grant"
        const val CMD_DPM_REVOKE_PERMISSION: String = "dpm.permission.revoke"
        const val CMD_DPM_IS_SUSPENDED: String = "dpm.package.is_suspended"
    }
}
