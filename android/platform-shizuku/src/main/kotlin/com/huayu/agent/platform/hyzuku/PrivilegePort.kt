package com.huayu.agent.platform.hyzuku

/**
 * Dual rootless privilege modes unified by the built-in `Hyzuku` engine.
 */
enum class PrivilegeMode {
    WirelessAdb,
    DeviceOwner,
}

/**
 * Granular capabilities exposed by the built-in `Hyzuku` dual-mode runtime.
 */
enum class PrivilegeCapability {
    /** Arbitrary bounded shell command execution over Wireless Debugging (`uid=2000`). */
    SHELL_EXEC,

    /** Official `DevicePolicyManager` runtime permission grant/revoke control. */
    POLICY_PERMISSION_GRANT,

    /** Official `DevicePolicyManager` package suspension query/update control. */
    POLICY_PACKAGE_SUSPEND,

    /** Read-only runtime capability and pairing state inspection. */
    DEVICE_STATUS,
}

/**
 * Runtime privilege availability snapshot exposed to UI and `core-rpc`.
 */
data class PrivilegeSnapshot(
    val activeMode: PrivilegeMode?,
    val wirelessState: WirelessPairingState,
    val deviceOwnerStatus: DeviceOwnerStatus,
    val rememberedGrant: HyzukuGrantRecord?,
) {
    val isReady: Boolean
        get() = deviceOwnerStatus.isDeviceOwner || wirelessState is WirelessPairingState.Paired
}

/**
 * Bounded privileged command request routed through `Hyzuku`.
 */
data class PrivilegeExecRequest(
    val command: String,
    val args: List<String> = emptyList(),
    val projectId: String? = null,
    val preferredMode: PrivilegeMode? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
) {
    init {
        require(command.isNotBlank()) { "Privileged command must not be blank" }
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_MAX_OUTPUT_BYTES: Int = 64 * 1024
    }
}

/**
 * Bounded privileged execution outcome.
 */
data class PrivilegeExecResult(
    val modeUsed: PrivilegeMode?,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean,
    val durationMs: Long,
)

/**
 * Unified rootless privilege port implemented by [HyzukuEngine].
 */
interface PrivilegePort {
    suspend fun querySnapshot(projectId: String? = null): PrivilegeSnapshot
    suspend fun pairWireless(request: WirelessPairingRequest, projectId: String? = null): WirelessPairingState
    suspend fun execute(request: PrivilegeExecRequest): PrivilegeExecResult
    suspend fun rememberGrant(record: HyzukuGrantRecord): Boolean
    suspend fun revokeGrant(projectId: String? = null): Boolean
    fun cancelActive(commandId: String? = null)
}
