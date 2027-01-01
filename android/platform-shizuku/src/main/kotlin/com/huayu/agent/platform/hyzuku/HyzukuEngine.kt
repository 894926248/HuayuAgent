package com.huayu.agent.platform.hyzuku

import android.content.Context
import com.huayu.agent.bridge.contracts.ExternalBridgeCommand
import com.huayu.agent.bridge.contracts.ExternalBridgeKind
import com.huayu.agent.bridge.contracts.ExternalBridgePort
import com.huayu.agent.bridge.contracts.ExternalBridgeResult
import com.huayu.agent.bridge.contracts.ExternalBridgeStatus

/**
 * Structured decision recorded for every `Hyzuku` privilege request.
 */
enum class PrivilegeAuditDecision {
    ALLOWED,
    DENIED_GRANT_REVOKED,
    DENIED_PROTECTED_PATH,
    DENIED_INVALID_INPUT,
    DENIED_UNSUPPORTED_OP,
    UNAVAILABLE,
    FAILED,
}

/**
 * Secret-free structured audit record emitted by [HyzukuEngine].
 *
 * Security invariant: NEVER contains pairing codes, private keys, tokens, command arguments,
 * stdout, or stderr payloads.
 */
data class PrivilegeAuditRecord(
    val timestampMs: Long,
    val scope: String,
    val mode: PrivilegeMode?,
    val operation: String,
    val decision: PrivilegeAuditDecision,
    val reasonCode: String? = null,
    val projectId: String? = null,
) {
    init {
        require(timestampMs >= 0L) { "timestampMs must be non-negative" }
        require(scope.isNotBlank()) { "scope must not be blank" }
        require(operation.isNotBlank()) { "operation must not be blank" }
    }
}

interface PrivilegeAuditSink {
    fun record(event: PrivilegeAuditRecord)
}

/**
 * Bounded, thread-safe in-memory ring buffer for structured privilege audit records.
 */
class InMemoryPrivilegeAuditLog(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : PrivilegeAuditSink {
    private val lock = Any()
    private val buffer = ArrayDeque<PrivilegeAuditRecord>()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    override fun record(event: PrivilegeAuditRecord) {
        synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(event)
        }
    }

    fun snapshot(): List<PrivilegeAuditRecord> = synchronized(lock) {
        buffer.toList()
    }

    fun clear() = synchronized(lock) {
        buffer.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 256
    }
}

/**
 * Built-in `Hyzuku` dual-mode rootless privilege engine.
 *
 * Unifies:
 * 1. Wireless Debugging `uid=2000` TLS pairing client & state machine.
 * 2. Official Android `DevicePolicyManager` Device Owner ([HyAdminReceiver]).
 *
 * Enforces capability-aware dual-mode routing, immutable protected-path denials,
 * secret-free structured audit logging, and graceful degradation when neither mode is active.
 * Never probes for external third-party privilege apps and carries zero copyleft code.
 */
class HyzukuEngine(
    private val deviceOwnerController: HyDeviceOwnerController,
    private val pairingClient: WirelessAdbPairingClient = UnboundWirelessAdbPairingClient(),
    private val grantStore: HyzukuGrantStore? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val auditSink: PrivilegeAuditSink = InMemoryPrivilegeAuditLog(),
    private val appDataDir: String? = null,
) : PrivilegePort {

    constructor(
        context: Context,
        pairingClient: WirelessAdbPairingClient = UnboundWirelessAdbPairingClient(),
        grantStore: HyzukuGrantStore? = null,
    ) : this(
        deviceOwnerController = HyDeviceOwnerController(context.applicationContext),
        pairingClient = pairingClient,
        grantStore = grantStore,
        appDataDir = resolveAppDataDir(context),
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

    fun availableCapabilities(): Set<PrivilegeCapability> {
        val caps = LinkedHashSet<PrivilegeCapability>()
        caps.addAll(deviceOwnerController.queryCapabilities())
        if (pairingClient.currentState() is WirelessPairingState.Paired) {
            caps.add(PrivilegeCapability.SHELL_EXEC)
        }
        return caps
    }

    fun auditSnapshot(): List<PrivilegeAuditRecord> =
        (auditSink as? InMemoryPrivilegeAuditLog)?.snapshot().orEmpty()

    override suspend fun pairWireless(
        request: WirelessPairingRequest,
        projectId: String?,
    ): WirelessPairingState {
        val scope = scopeLabel(projectId)
        val state = try {
            if (!WirelessPairingCodeValidator.isValid(request.pairingCode)) {
                recordAudit(
                    scope = scope,
                    mode = PrivilegeMode.WirelessAdb,
                    operation = OP_PAIR_WIRELESS,
                    decision = PrivilegeAuditDecision.DENIED_INVALID_INPUT,
                    reasonCode = WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                    projectId = projectId,
                )
                return WirelessPairingState.Failed.redacted(
                    reasonCode = WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                    retryable = true,
                    rawDetail = "Pairing code must be exactly 6 ASCII digits",
                    transientSecrets = listOf(request.pairingCode),
                )
            }
            pairingClient.pair(request)
        } finally {
            request.clearPairingCode()
        }

        when (state) {
            is WirelessPairingState.Paired -> {
                if (grantStore != null) {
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
                recordAudit(
                    scope = scope,
                    mode = PrivilegeMode.WirelessAdb,
                    operation = OP_PAIR_WIRELESS,
                    decision = PrivilegeAuditDecision.ALLOWED,
                    projectId = projectId,
                )
            }

            is WirelessPairingState.Failed -> {
                val decision = when (state.reasonCode) {
                    WirelessAdbPairingClient.REASON_TRANSPORT_UNBOUND,
                    WirelessAdbPairingClient.REASON_SPAKE2_UNBOUND ->
                        PrivilegeAuditDecision.UNAVAILABLE
                    WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                    WirelessAdbPairingClient.REASON_TARGET_REJECTED ->
                        PrivilegeAuditDecision.DENIED_INVALID_INPUT
                    else ->
                        PrivilegeAuditDecision.FAILED
                }
                recordAudit(
                    scope = scope,
                    mode = PrivilegeMode.WirelessAdb,
                    operation = OP_PAIR_WIRELESS,
                    decision = decision,
                    reasonCode = state.reasonCode,
                    projectId = projectId,
                )
            }

            else -> Unit
        }
        return state
    }

    override suspend fun execute(request: PrivilegeExecRequest): PrivilegeExecResult {
        val scope = scopeLabel(request.projectId)
        val capability = classifyCapability(request.command)
        val snapshot = querySnapshot(request.projectId)

        // Status query always succeeds gracefully even when neither mode is active.
        if (capability == PrivilegeCapability.DEVICE_STATUS) {
            recordAudit(
                scope = scope,
                mode = snapshot.activeMode,
                operation = request.command,
                decision = PrivilegeAuditDecision.ALLOWED,
                projectId = request.projectId,
            )
            val statusJson = buildStatusJson(snapshot)
            return PrivilegeExecResult(
                modeUsed = snapshot.activeMode,
                exitCode = 0,
                stdout = statusJson,
                stderr = "",
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        // Hard-block revoked grants before dispatch.
        if (snapshot.rememberedGrant != null && !snapshot.rememberedGrant.granted) {
            recordAudit(
                scope = scope,
                mode = null,
                operation = request.command,
                decision = PrivilegeAuditDecision.DENIED_GRANT_REVOKED,
                reasonCode = ERR_GRANT_REVOKED,
                projectId = request.projectId,
            )
            return PrivilegeExecResult(
                modeUsed = null,
                exitCode = 126,
                stdout = "",
                stderr = ERR_GRANT_REVOKED,
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        // Hard-block protected internal paths (including symlink targets) even under full-access grants.
        val protectedDenial = HyzukuProtectedPaths.findDeniedInArgs(
            listOf(request.command) + request.args,
            appDataDir,
        )
        if (protectedDenial != null) {
            val reason = "$ERR_PROTECTED_PATH_DENIED:${protectedDenial.reasonCode}"
            recordAudit(
                scope = scope,
                mode = null,
                operation = request.command,
                decision = PrivilegeAuditDecision.DENIED_PROTECTED_PATH,
                reasonCode = protectedDenial.reasonCode,
                projectId = request.projectId,
            )
            return PrivilegeExecResult(
                modeUsed = null,
                exitCode = 126,
                stdout = "",
                stderr = reason,
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        // Graceful degradation when neither privilege mode is active.
        val ownerReady = snapshot.deviceOwnerStatus.isDeviceOwner
        val wirelessReady = snapshot.wirelessState is WirelessPairingState.Paired
        if (!ownerReady && !wirelessReady) {
            recordAudit(
                scope = scope,
                mode = null,
                operation = request.command,
                decision = PrivilegeAuditDecision.UNAVAILABLE,
                reasonCode = ERR_PRIVILEGE_UNAVAILABLE,
                projectId = request.projectId,
            )
            return PrivilegeExecResult(
                modeUsed = null,
                exitCode = 127,
                stdout = "",
                stderr = ERR_PRIVILEGE_UNAVAILABLE,
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        // Capability-aware dual-mode routing.
        val targetMode = routeModeForCapability(
            capability = capability,
            ownerReady = ownerReady,
            wirelessReady = wirelessReady,
            preferred = request.preferredMode ?: snapshot.rememberedGrant?.preferredMode,
        )
        if (targetMode == null) {
            val missingReason = when (capability) {
                PrivilegeCapability.SHELL_EXEC -> "$ERR_CAPABILITY_UNAVAILABLE:WirelessAdb"
                PrivilegeCapability.POLICY_PERMISSION_GRANT,
                PrivilegeCapability.POLICY_PACKAGE_SUSPEND -> "$ERR_CAPABILITY_UNAVAILABLE:DeviceOwner"
                PrivilegeCapability.DEVICE_STATUS -> ERR_PRIVILEGE_UNAVAILABLE
            }
            recordAudit(
                scope = scope,
                mode = snapshot.activeMode,
                operation = request.command,
                decision = PrivilegeAuditDecision.UNAVAILABLE,
                reasonCode = missingReason,
                projectId = request.projectId,
            )
            return PrivilegeExecResult(
                modeUsed = null,
                exitCode = 127,
                stdout = "",
                stderr = missingReason,
                truncated = false,
                timedOut = false,
                durationMs = 0L,
            )
        }

        val result = when (targetMode) {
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

        val decision = when {
            result.exitCode == 0 -> PrivilegeAuditDecision.ALLOWED
            result.stderr == ERR_DPM_UNSUPPORTED_OP -> PrivilegeAuditDecision.DENIED_UNSUPPORTED_OP
            result.stderr == ERR_INVALID_ARGUMENTS -> PrivilegeAuditDecision.DENIED_INVALID_INPUT
            else -> PrivilegeAuditDecision.FAILED
        }
        recordAudit(
            scope = scope,
            mode = result.modeUsed,
            operation = request.command,
            decision = decision,
            reasonCode = if (result.exitCode == 0) null else WirelessErrorRedactor.redact(result.stderr),
            projectId = request.projectId,
        )
        return result
    }

    override suspend fun rememberGrant(record: HyzukuGrantRecord): Boolean {
        val ok = grantStore?.save(record) ?: false
        recordAudit(
            scope = scopeLabel(record.projectId),
            mode = record.preferredMode,
            operation = OP_REMEMBER_GRANT,
            decision = if (ok) PrivilegeAuditDecision.ALLOWED else PrivilegeAuditDecision.FAILED,
            reasonCode = if (ok) null else "GRANT_STORE_UNAVAILABLE",
            projectId = record.projectId,
        )
        return ok
    }

    override suspend fun revokeGrant(projectId: String?): Boolean {
        val cleared = grantStore?.clear(projectId) ?: true
        if (projectId == null) {
            pairingClient.disconnect()
        }
        recordAudit(
            scope = scopeLabel(projectId),
            mode = null,
            operation = OP_REVOKE_GRANT,
            decision = if (cleared) PrivilegeAuditDecision.ALLOWED else PrivilegeAuditDecision.FAILED,
            projectId = projectId,
        )
        return cleared
    }

    override fun cancelActive(commandId: String?) {
        pairingClient.cancelActive(commandId)
    }

    fun dispose() {
        pairingClient.dispose()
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
                    ExternalBridgeStatus.PermissionDenied(ERR_GRANT_REVOKED)

                snapshot.deviceOwnerStatus.isDeviceOwner ->
                    ExternalBridgeStatus.Available(version = "hyzuku-device-owner/1")

                snapshot.wirelessState is WirelessPairingState.Paired ->
                    ExternalBridgeStatus.Available(
                        version = snapshot.wirelessState.transportVersion
                            ?: DefaultWirelessAdbPairingClient.DEFAULT_TRANSPORT_VERSION,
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

            CMD_DPM_SET_SUSPENDED -> {
                if (request.args.size != 2) {
                    return invalidArgsResult(PrivilegeMode.DeviceOwner, startMs)
                }
                val suspended = request.args[1].toBooleanStrictOrNull()
                    ?: return invalidArgsResult(PrivilegeMode.DeviceOwner, startMs)
                val ok = deviceOwnerController.setPackageSuspended(request.args[0], suspended)
                policyOutcome(ok, startMs)
            }

            else -> PrivilegeExecResult(
                modeUsed = PrivilegeMode.DeviceOwner,
                exitCode = 126,
                stdout = "",
                stderr = ERR_DPM_UNSUPPORTED_OP,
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
            stderr = ERR_INVALID_ARGUMENTS,
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )

    private fun classifyCapability(command: String): PrivilegeCapability = when {
        command == CMD_HYZUKU_STATUS -> PrivilegeCapability.DEVICE_STATUS
        command == CMD_DPM_GRANT_PERMISSION || command == CMD_DPM_REVOKE_PERMISSION ->
            PrivilegeCapability.POLICY_PERMISSION_GRANT
        command == CMD_DPM_IS_SUSPENDED || command == CMD_DPM_SET_SUSPENDED ->
            PrivilegeCapability.POLICY_PACKAGE_SUSPEND
        command.startsWith("dpm.") -> PrivilegeCapability.POLICY_PERMISSION_GRANT
        else -> PrivilegeCapability.SHELL_EXEC
    }

    private fun routeModeForCapability(
        capability: PrivilegeCapability,
        ownerReady: Boolean,
        wirelessReady: Boolean,
        preferred: PrivilegeMode?,
    ): PrivilegeMode? = when (capability) {
        PrivilegeCapability.POLICY_PERMISSION_GRANT,
        PrivilegeCapability.POLICY_PACKAGE_SUSPEND ->
            if (ownerReady) PrivilegeMode.DeviceOwner else null

        PrivilegeCapability.SHELL_EXEC ->
            if (wirelessReady) PrivilegeMode.WirelessAdb else null

        PrivilegeCapability.DEVICE_STATUS ->
            resolveActiveMode(
                preferred = preferred,
                deviceOwner = DeviceOwnerStatus(ownerReady, ownerReady, false),
                wireless = if (wirelessReady) {
                    WirelessPairingState.Paired(
                        keyRef = com.huayu.agent.bridge.contracts.CredentialRef("vault/hyzuku/wireless"),
                        pairedAtMs = 0L,
                    )
                } else {
                    WirelessPairingState.Idle
                },
            )
    }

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

    private fun buildStatusJson(snapshot: PrivilegeSnapshot): String {
        val active = snapshot.activeMode?.name ?: "none"
        val owner = snapshot.deviceOwnerStatus.isDeviceOwner
        val wireless = snapshot.wirelessState is WirelessPairingState.Paired
        val granted = snapshot.rememberedGrant?.granted ?: false
        return """{"activeMode":"$active","deviceOwner":$owner,"wirelessPaired":$wireless,"grantRemembered":$granted}"""
    }

    private fun scopeLabel(projectId: String?): String =
        if (projectId.isNullOrBlank()) "global" else "project:$projectId"

    private fun recordAudit(
        scope: String,
        mode: PrivilegeMode?,
        operation: String,
        decision: PrivilegeAuditDecision,
        reasonCode: String? = null,
        projectId: String? = null,
    ) {
        auditSink.record(
            PrivilegeAuditRecord(
                timestampMs = clockMs(),
                scope = scope,
                mode = mode,
                operation = operation.take(96),
                decision = decision,
                reasonCode = WirelessErrorRedactor.redact(reasonCode),
                projectId = projectId,
            ),
        )
    }

    companion object {
        const val CMD_HYZUKU_STATUS: String = "hyzuku.status"
        const val CMD_DPM_GRANT_PERMISSION: String = "dpm.permission.grant"
        const val CMD_DPM_REVOKE_PERMISSION: String = "dpm.permission.revoke"
        const val CMD_DPM_IS_SUSPENDED: String = "dpm.package.is_suspended"
        const val CMD_DPM_SET_SUSPENDED: String = "dpm.package.set_suspended"

        const val ERR_GRANT_REVOKED: String = "HYZUKU_GRANT_REVOKED"
        const val ERR_PRIVILEGE_UNAVAILABLE: String = "HYZUKU_PRIVILEGE_UNAVAILABLE"
        const val ERR_CAPABILITY_UNAVAILABLE: String = "HYZUKU_CAPABILITY_UNAVAILABLE"
        const val ERR_PROTECTED_PATH_DENIED: String = "HYZUKU_PROTECTED_PATH_DENIED"
        const val ERR_DPM_UNSUPPORTED_OP: String = "DEVICE_OWNER_UNSUPPORTED_OP"
        const val ERR_INVALID_ARGUMENTS: String = "INVALID_ARGUMENTS"

        private const val OP_PAIR_WIRELESS = "hyzuku.pair.wireless"
        private const val OP_REMEMBER_GRANT = "hyzuku.grant.remember"
        private const val OP_REVOKE_GRANT = "hyzuku.grant.revoke"

        private fun resolveAppDataDir(context: Context): String? =
            runCatching { context.applicationContext.applicationInfo?.dataDir }.getOrNull()
    }
}
