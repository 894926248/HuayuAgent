package com.huayu.agent.platform.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicReference

/**
 * Payload emitted when an [AlarmManager] wakeup fires.
 */
data class AlarmTriggerEvent(
    val automationId: String,
    val runOnce: Boolean,
    val actionMode: AutomationActionMode,
    val triggeredAtMs: Long,
)

/**
 * Host sink wired in Wave 3 (`app` / `core-bridge/runtime`) to forward alarm wakeups
 * into `core-rpc` automations without coupling `platform-keepalive` to FFI.
 */
fun interface AlarmTriggerDispatcher {
    fun onAlarmTriggered(event: AlarmTriggerEvent)
}

/**
 * BroadcastReceiver target for [AlarmSchedulerAdapter].
 *
 * Acquires a bounded reference-counted wake lock during handoff and releases it
 * unconditionally inside a `finally` block.
 */
class AlarmTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_AUTOMATION_ALARM) return
        val automationId = intent.getStringExtra(EXTRA_AUTOMATION_ID)?.takeIf { it.isNotBlank() } ?: return
        val runOnce = intent.getBooleanExtra(EXTRA_RUN_ONCE, false)
        val actionMode = intent.getStringExtra(EXTRA_ACTION_MODE)
            ?.let { raw -> runCatching { AutomationActionMode.valueOf(raw) }.getOrNull() }
            ?: AutomationActionMode.NotifyModel

        val event = AlarmTriggerEvent(
            automationId = automationId,
            runOnce = runOnce,
            actionMode = actionMode,
            triggeredAtMs = System.currentTimeMillis(),
        )

        val wakeLock = KeepAliveForegroundService.sharedWakeLock(context)
        val token = wakeLock.acquire(
            tag = "alarm:$automationId",
            timeoutMs = ALARM_HANDOFF_WAKELOCK_MS,
        )
        try {
            val hostDispatcher = dispatcherRef.get()
            if (hostDispatcher != null) {
                hostDispatcher.onAlarmTriggered(event)
            } else {
                KeepAliveForegroundService.notifyAlarmFired(context, event)
            }
        } finally {
            wakeLock.release(token)
        }
    }

    companion object {
        const val ACTION_AUTOMATION_ALARM: String = "com.huayu.agent.action.AUTOMATION_ALARM"
        const val EXTRA_AUTOMATION_ID: String = "extra_automation_id"
        const val EXTRA_RUN_ONCE: String = "extra_run_once"
        const val EXTRA_ACTION_MODE: String = "extra_action_mode"
        private const val ALARM_HANDOFF_WAKELOCK_MS: Long = 15_000L

        private val dispatcherRef = AtomicReference<AlarmTriggerDispatcher?>()

        fun registerDispatcher(dispatcher: AlarmTriggerDispatcher?) {
            dispatcherRef.set(dispatcher)
        }
    }
}
