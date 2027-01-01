package com.huayu.agent.bridge.contracts

/**
 * Scheduling precision tier backed solely by Android `AlarmManager` (no external job scheduler).
 */
enum class AlarmPrecision {
    Exact,
    InexactFallback,
}

/**
 * Desired wakeup request projected from `huayu-agent-automations`.
 */
data class ScheduledAlarmRequest(
    val automationId: String,
    val triggerAtMs: Long,
    val precision: AlarmPrecision = AlarmPrecision.Exact,
    val runOnce: Boolean = false,
) {
    init {
        require(automationId.isNotBlank()) { "automationId must not be blank" }
        require(triggerAtMs > 0L) { "triggerAtMs must be positive epoch milliseconds" }
    }
}

/**
 * Result of applying a desired wakeup onto the Android `AlarmManager`.
 */
sealed interface AlarmScheduleResult {
    data class Scheduled(
        val precision: AlarmPrecision,
        val effectiveTriggerAtMs: Long,
    ) : AlarmScheduleResult

    data class PermissionRequired(val reasonCode: String) : AlarmScheduleResult

    data class Rejected(val reasonCode: String) : AlarmScheduleResult
}

/**
 * Host alarm scheduler port implemented by `android/platform-keepalive` in Wave 2.
 */
interface AlarmSchedulerPort {
    fun schedule(request: ScheduledAlarmRequest): AlarmScheduleResult
    fun cancel(automationId: String)
    fun canScheduleExactAlarms(): Boolean
}
