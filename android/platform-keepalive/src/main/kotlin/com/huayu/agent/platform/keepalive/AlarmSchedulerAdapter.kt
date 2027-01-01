package com.huayu.agent.platform.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.huayu.agent.bridge.contracts.AlarmPrecision
import com.huayu.agent.bridge.contracts.AlarmScheduleResult
import com.huayu.agent.bridge.contracts.AlarmSchedulerPort
import com.huayu.agent.bridge.contracts.ScheduledAlarmRequest

/**
 * Automation execution action mode carried through [AlarmManager] wakeups.
 */
enum class AutomationActionMode {
    NotifyModel,
    RunScript,
    ScriptThenNotify,
}

/**
 * [AlarmSchedulerPort] implementation backed solely by Android [AlarmManager].
 *
 * Supports exact wakeups (`setExactAndAllowWhileIdle`) with automatic graceful
 * degradation to inexact Doze-friendly wakeups (`setAndAllowWhileIdle`) when exact
 * alarm privilege has not been granted on Android 12+.
 */
class AlarmSchedulerAdapter(
    private val context: Context,
    private val alarmManager: AlarmManager = context.getSystemService(AlarmManager::class.java),
    private val allowFallbackOnExactDenied: Boolean = true,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : AlarmSchedulerPort {

    override fun canScheduleExactAlarms(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

    override fun schedule(request: ScheduledAlarmRequest): AlarmScheduleResult {
        return scheduleWithAction(request, actionMode = AutomationActionMode.NotifyModel)
    }

    /**
     * Schedules an automation wakeup carrying its [AutomationActionMode] payload.
     */
    fun scheduleWithAction(
        request: ScheduledAlarmRequest,
        actionMode: AutomationActionMode,
    ): AlarmScheduleResult {
        val nowMs = clockMs()
        val effectiveTriggerMs = if (request.triggerAtMs < nowMs) {
            nowMs + MIN_PAST_GRACE_MS
        } else {
            request.triggerAtMs
        }

        val pendingIntent = buildAlarmPendingIntent(
            automationId = request.automationId,
            runOnce = request.runOnce,
            actionMode = actionMode,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return AlarmScheduleResult.Rejected("PENDING_INTENT_UNAVAILABLE")

        return try {
            val useExact = request.precision == AlarmPrecision.Exact && canScheduleExactAlarms()
            if (useExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    effectiveTriggerMs,
                    pendingIntent,
                )
                AlarmScheduleResult.Scheduled(
                    precision = AlarmPrecision.Exact,
                    effectiveTriggerAtMs = effectiveTriggerMs,
                )
            } else if (request.precision == AlarmPrecision.Exact && !allowFallbackOnExactDenied) {
                AlarmScheduleResult.PermissionRequired("EXACT_ALARM_PERMISSION_REQUIRED")
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    effectiveTriggerMs,
                    pendingIntent,
                )
                AlarmScheduleResult.Scheduled(
                    precision = AlarmPrecision.InexactFallback,
                    effectiveTriggerAtMs = effectiveTriggerMs,
                )
            }
        } catch (_: SecurityException) {
            if (allowFallbackOnExactDenied) {
                runCatching {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        effectiveTriggerMs,
                        pendingIntent,
                    )
                }.fold(
                    onSuccess = {
                        AlarmScheduleResult.Scheduled(
                            precision = AlarmPrecision.InexactFallback,
                            effectiveTriggerAtMs = effectiveTriggerMs,
                        )
                    },
                    onFailure = {
                        AlarmScheduleResult.PermissionRequired("EXACT_ALARM_PERMISSION_DENIED")
                    },
                )
            } else {
                AlarmScheduleResult.PermissionRequired("EXACT_ALARM_PERMISSION_DENIED")
            }
        } catch (_: IllegalArgumentException) {
            AlarmScheduleResult.Rejected("INVALID_ALARM_REQUEST")
        }
    }

    override fun cancel(automationId: String) {
        if (automationId.isBlank()) return
        val existing = buildAlarmPendingIntent(
            automationId = automationId,
            runOnce = false,
            actionMode = AutomationActionMode.NotifyModel,
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    /**
     * Builds the system settings intent for requesting exact alarm capability on Android 12+.
     */
    fun createExactAlarmSettingsIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun buildAlarmPendingIntent(
        automationId: String,
        runOnce: Boolean,
        actionMode: AutomationActionMode,
        flags: Int,
    ): PendingIntent? {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).apply {
            action = AlarmTriggerReceiver.ACTION_AUTOMATION_ALARM
            putExtra(AlarmTriggerReceiver.EXTRA_AUTOMATION_ID, automationId)
            putExtra(AlarmTriggerReceiver.EXTRA_RUN_ONCE, runOnce)
            putExtra(AlarmTriggerReceiver.EXTRA_ACTION_MODE, actionMode.name)
        }
        val requestCode = stableRequestCode(automationId)
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private fun stableRequestCode(automationId: String): Int {
        // Stable non-negative 31-bit hash avoiding collisions with zero.
        val hash = automationId.hashCode() and 0x7FFFFFFF
        return if (hash == 0) 1 else hash
    }

    companion object {
        private const val MIN_PAST_GRACE_MS: Long = 1_000L
    }
}
