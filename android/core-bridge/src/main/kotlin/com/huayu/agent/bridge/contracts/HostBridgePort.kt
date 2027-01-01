package com.huayu.agent.bridge.contracts

/**
 * Aggregate host-side callback surface mirroring Rust UniFFI `HostBridgeCallback`.
 *
 * Wave 2 (`platform-keepalive`, `platform-shizuku`, `platform-termux`) implements the
 * individual sub-ports; Wave 3 (`core-bridge/runtime`) adapts them onto UniFFI callbacks.
 */
interface HostBridgePort {
    val secretStore: SecretStore
    val alarmScheduler: AlarmSchedulerPort
    val wakeLockPort: WakeLockPort
    val externalBridges: Map<ExternalBridgeKind, ExternalBridgePort>

    /**
     * Resolves a [CredentialRef] transiently for native TLS injection.
     * Implementations MUST never log or persist the returned plaintext secret.
     */
    fun resolveSecret(credentialRef: String): String?

    /**
     * Schedules an automation wakeup timestamp via Android `AlarmManager`.
     */
    fun scheduleAlarm(automationId: String, triggerAtMs: Long): AlarmScheduleResult

    /**
     * Acquires a reference-counted wake lock and returns its opaque token id.
     */
    fun acquireWakeLock(tag: String): Long

    /**
     * Releases a previously acquired wake lock token.
     */
    fun releaseWakeLock(token: Long): Boolean

    /**
     * Executes a bounded external bridge request encoded as JSON (Shizuku / Termux).
     */
    fun execExternalBridgeJson(kind: String, payloadJson: String): String
}
