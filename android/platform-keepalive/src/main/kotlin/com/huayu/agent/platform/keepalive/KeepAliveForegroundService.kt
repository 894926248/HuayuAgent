package com.huayu.agent.platform.keepalive

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.huayu.agent.bridge.contracts.WakeLockPort
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Android 14+ compliant `specialUse` Foreground Service protecting active agent runs,
 * streaming tool loops, and scheduled `AlarmManager` automation wakeups.
 *
 * Declares `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` in `AndroidManifest.xml`.
 * Every wake lock lease acquired through this service is released on completion or
 * unconditionally inside [onDestroy].
 */
class KeepAliveForegroundService : Service() {

    private val activeTaskCount = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForegroundCompat()
                stopSelf(startId)
                return START_NOT_STICKY
            }

            ACTION_TASK_STARTED -> {
                val count = activeTaskCount.incrementAndGet()
                promoteToForeground(count)
            }

            ACTION_TASK_FINISHED -> {
                val count = activeTaskCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
                if (count == 0) {
                    stopForegroundCompat()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                updateNotification(count)
            }

            ACTION_ALARM_FIRED -> {
                val count = activeTaskCount.get().coerceAtLeast(1)
                promoteToForeground(count)
            }

            else -> {
                promoteToForeground(activeTaskCount.get())
            }
        }
        return if (activeTaskCount.get() > 0) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeTaskCount.set(0)
        sharedWakeLock(applicationContext).releaseAll()
        super.onDestroy()
    }

    private fun promoteToForeground(activeCount: Int) {
        val notification = buildNotification(activeCount)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startSpecialUseForeground(notification)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun startSpecialUseForeground(notification: Notification) {
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    private fun updateNotification(activeCount: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(activeCount))
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun buildNotification(activeCount: Int): Notification {
        val contentText = if (activeCount > 0) {
            getString(R.string.hy_keepalive_notification_active, activeCount)
        } else {
            getString(R.string.hy_keepalive_notification_idle)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(getString(R.string.hy_keepalive_notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val CHANNEL_ID: String = "huayu_agent_keepalive"
        const val NOTIFICATION_ID: Int = 2001

        const val ACTION_START: String = "com.huayu.agent.keepalive.START"
        const val ACTION_STOP: String = "com.huayu.agent.keepalive.STOP"
        const val ACTION_TASK_STARTED: String = "com.huayu.agent.keepalive.TASK_STARTED"
        const val ACTION_TASK_FINISHED: String = "com.huayu.agent.keepalive.TASK_FINISHED"
        const val ACTION_ALARM_FIRED: String = "com.huayu.agent.keepalive.ALARM_FIRED"

        private val wakeLockRef = AtomicReference<RefCountWakeLock?>()

        /**
         * Returns the process-scoped reference-counted [RefCountWakeLock] implementing [WakeLockPort].
         */
        fun sharedWakeLock(context: Context): RefCountWakeLock {
            wakeLockRef.get()?.let { return it }
            val appContext = context.applicationContext
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            val created = RefCountWakeLock(AndroidWakeLockBackend(powerManager))
            return if (wakeLockRef.compareAndSet(null, created)) {
                created
            } else {
                wakeLockRef.get()!!
            }
        }

        fun wakeLockPort(context: Context): WakeLockPort = sharedWakeLock(context)

        fun startForTask(context: Context) {
            dispatchServiceIntent(context, ACTION_TASK_STARTED)
        }

        fun finishTask(context: Context) {
            val intent = Intent(context.applicationContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_TASK_FINISHED
            }
            runCatching { context.applicationContext.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.applicationContext.stopService(intent) }
        }

        internal fun notifyAlarmFired(context: Context, event: AlarmTriggerEvent) {
            val intent = Intent(context.applicationContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_ALARM_FIRED
                putExtra(AlarmTriggerReceiver.EXTRA_AUTOMATION_ID, event.automationId)
                putExtra(AlarmTriggerReceiver.EXTRA_RUN_ONCE, event.runOnce)
                putExtra(AlarmTriggerReceiver.EXTRA_ACTION_MODE, event.actionMode.name)
            }
            runCatching { context.applicationContext.startForegroundService(intent) }
        }

        private fun dispatchServiceIntent(context: Context, action: String) {
            val intent = Intent(context.applicationContext, KeepAliveForegroundService::class.java).apply {
                this.action = action
            }
            runCatching { context.applicationContext.startForegroundService(intent) }
        }

        private fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.hy_keepalive_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.hy_keepalive_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
