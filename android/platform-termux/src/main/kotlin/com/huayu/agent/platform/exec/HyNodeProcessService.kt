package com.huayu.agent.platform.exec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import kotlin.system.exitProcess

internal object HyNodeNative {
    @JvmStatic external fun runNode(
        args: Array<String>,
        cwd: String,
        envEntries: Array<String>,
        stdoutPath: String,
        stderrPath: String,
    ): Int
}

/** One VM per process. This is process isolation, not a different UID or a security sandbox. */
class HyNodeProcessService : Service() {
    private var started = false
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            RUN -> start(message)
            FINISH -> terminate(0)
            CANCEL -> terminate(1)
            else -> error("Unknown HyNode message")
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onUnbind(intent: Intent): Boolean {
        // Also dispose of the VM if the client dies without sending FINISH.
        if (started) terminate(1)
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onTimeout(startId: Int) = terminate(1)
    override fun onTimeout(startId: Int, fgsType: Int) = terminate(1)

    private var authService = false

    private fun promoteForLogin() {
        try {
            val channel = NotificationChannel("hy_node_auth", "Google OAuth", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, channel.id)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Gemini CLI · Google OAuth")
                .setOngoing(true)
                .build()
            // shortService requires a started service, not just a binding.
            startService(Intent(this, HyNodeProcessService::class.java))
            authService = true
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(4107, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } else {
                startForeground(4107, notification)
            }
        } catch (_: RuntimeException) {
            // ROM policy may deny promotion. Retain only the original client binding.
            if (authService) stopSelf()
            authService = false
            android.util.Log.w("HyNode", "OAuth foreground service unavailable")
        }
    }

    private fun terminate(code: Int) {
        if (authService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        if (code != 0) Process.killProcess(Process.myPid())
        exitProcess(code)
    }

    private fun start(message: Message) {
        check(!started) { "HyNode process cannot be reused" }
        started = true
        val reply = message.replyTo
        val request = message.data
        if (request.getBoolean("keepAliveForeground")) promoteForLogin()
        Thread(null, {
            val result = try {
                // Let the APK linker handle both extracted and directly mapped libraries.
                System.loadLibrary("hy_node_bridge")
                val code = HyNodeNative.runNode(
                    requireNotNull(request.getStringArray("args")),
                    requireNotNull(request.getString("cwd")),
                    requireNotNull(request.getStringArray("env")),
                    requireNotNull(request.getString("stdout")),
                    requireNotNull(request.getString("stderr")),
                )
                Message.obtain(null, RESULT, code, 0)
            } catch (_: UnsatisfiedLinkError) {
                Message.obtain(null, UNAVAILABLE)
            }
            try {
                reply.send(result)
            } catch (_: RemoteException) {
                terminate(1) // Client already gone.
            }
        }, "HyNode", 8L * 1024 * 1024).start()
    }

    internal companion object {
        const val RUN = 1
        const val RESULT = 2
        const val UNAVAILABLE = 3
        const val FINISH = 4
        const val CANCEL = 5
    }
}
