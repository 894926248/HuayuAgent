package com.huayu.agent.platform.keepalive

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Step identifier for user-guided background reliability setup (with Vivo OriginOS support).
 */
enum class KeepAliveGuideStepId {
    BatteryOptimization,
    ExactAlarm,
    VivoAutostart,
    RecentsLock,
}

/**
 * Actionable keep-alive guidance entry rendered by UI modules via `DawnUI`.
 */
data class KeepAliveGuideStep(
    val id: KeepAliveGuideStepId,
    val titleResId: Int,
    val descriptionResId: Int,
    val completed: Boolean,
    val settingsIntent: Intent?,
)

/**
 * Builds Vivo OriginOS and stock Android keep-alive onboarding steps without crashing
 * when vendor-specific settings activities are unavailable.
 */
class VivoKeepAliveGuide(
    private val context: Context,
) {
    /**
     * Returns `true` when running on a Vivo / iQOO device (OriginOS or FuntouchOS).
     */
    fun isVivoFamilyDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        if (manufacturer.contains("vivo") || brand.contains("vivo") || brand.contains("iqoo")) {
            return true
        }
        return readSystemProperty("ro.vivo.os.version").isNotBlank()
    }

    /**
     * Returns the ordered list of keep-alive configuration steps and their current status.
     */
    fun buildGuideSteps(): List<KeepAliveGuideStep> {
        val steps = mutableListOf<KeepAliveGuideStep>()

        steps += KeepAliveGuideStep(
            id = KeepAliveGuideStepId.BatteryOptimization,
            titleResId = R.string.hy_vivo_guide_battery_title,
            descriptionResId = R.string.hy_vivo_guide_battery_desc,
            completed = isIgnoringBatteryOptimizations(),
            settingsIntent = resolveBatteryOptimizationIntent(),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            steps += KeepAliveGuideStep(
                id = KeepAliveGuideStepId.ExactAlarm,
                titleResId = R.string.hy_vivo_guide_exact_alarm_title,
                descriptionResId = R.string.hy_vivo_guide_exact_alarm_desc,
                completed = canScheduleExactAlarms(),
                settingsIntent = resolveExactAlarmIntent(),
            )
        }

        if (isVivoFamilyDevice()) {
            steps += KeepAliveGuideStep(
                id = KeepAliveGuideStepId.VivoAutostart,
                titleResId = R.string.hy_vivo_guide_autostart_title,
                descriptionResId = R.string.hy_vivo_guide_autostart_desc,
                completed = false,
                settingsIntent = resolveVivoAutostartIntent(),
            )
            steps += KeepAliveGuideStep(
                id = KeepAliveGuideStepId.RecentsLock,
                titleResId = R.string.hy_vivo_guide_lock_title,
                descriptionResId = R.string.hy_vivo_guide_lock_desc,
                completed = false,
                settingsIntent = null,
            )
        }

        return steps
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    private fun canScheduleExactAlarms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    private fun resolveBatteryOptimizationIntent(): Intent {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return direct.takeIf(::canResolve) ?: appDetailsIntent()
    }

    private fun resolveExactAlarmIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }.takeIf(::canResolve) ?: appDetailsIntent()
        } else {
            appDetailsIntent()
        }
    }

    private fun resolveVivoAutostartIntent(): Intent {
        val candidates = listOf(
            ComponentName(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            ),
            ComponentName(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.PurviewTabActivity",
            ),
            ComponentName(
                "com.vivo.abe",
                "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
            ),
        )
        for (component in candidates) {
            val intent = Intent().apply {
                this.component = component
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolve(intent)) return intent
        }
        return appDetailsIntent()
    }

    private fun appDetailsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun canResolve(intent: Intent): Boolean =
        intent.resolveActivity(context.packageManager) != null

    private fun readSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String).orEmpty()
    }.getOrDefault("")
}
