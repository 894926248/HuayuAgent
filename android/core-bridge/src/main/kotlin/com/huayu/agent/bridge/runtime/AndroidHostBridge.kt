package com.huayu.agent.bridge.runtime

import com.huayu.agent.bridge.contracts.*
import kotlinx.coroutines.runBlocking

/** Only explicit platform adapters are enabled. JSON command execution stays disabled. */
class AndroidHostBridge(
    override val secretStore: SecretStore,
    override val alarmScheduler: AlarmSchedulerPort,
    override val wakeLockPort: WakeLockPort,
) : HostBridgePort {
    override val externalBridges = emptyMap<ExternalBridgeKind, ExternalBridgePort>()

    override fun resolveSecret(credentialRef: String): String? {
        val chars = runBlocking { secretStore.resolve(CredentialRef(credentialRef)) } ?: return null
        return try { chars.concatToString() } finally { chars.fill('\u0000') }
    }

    override fun scheduleAlarm(automationId: String, triggerAtMs: Long) =
        alarmScheduler.schedule(ScheduledAlarmRequest(automationId, triggerAtMs))

    override fun acquireWakeLock(tag: String) = wakeLockPort.acquire(tag).id
    override fun releaseWakeLock(token: Long) = wakeLockPort.release(WakeLockToken(token))
    override fun execExternalBridgeJson(kind: String, payloadJson: String) =
        """{"ok":false,"code":"BRIDGE_UNAVAILABLE"}"""
}
