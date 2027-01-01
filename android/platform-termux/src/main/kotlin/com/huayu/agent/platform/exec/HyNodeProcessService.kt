package com.huayu.agent.platform.exec

import android.app.Service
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
            FINISH -> exitProcess(0) // Client has received the reply.
            CANCEL -> Process.killProcess(Process.myPid()) // Never wait on a hung V8 thread.
            else -> error("Unknown HyNode message")
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onUnbind(intent: Intent): Boolean {
        // Also dispose of the VM if the client dies without sending FINISH.
        if (started) Process.killProcess(Process.myPid())
        return false
    }

    private fun start(message: Message) {
        check(!started) { "HyNode process cannot be reused" }
        started = true
        val reply = message.replyTo
        val request = message.data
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
                exitProcess(1) // Client already gone.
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
