package com.huayu.agent.platform.exec

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class HyNodeResult(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

internal data class HyNodeRequest(
    val argv: Array<String>, val cwd: String, val env: Array<String>, val keepAliveForeground: Boolean,
)

/** Args exclude argv[0]. Run trusted code only: :hy_node retains the application's permissions. */
class HyNodeRunner internal constructor(private val execute: suspend (HyNodeRequest) -> HyNodeResult?) {
    constructor(context: Context) : this(NodeBinding(context.applicationContext)::execute)

    suspend fun run(
        args: List<String>,
        cwd: String,
        env: Map<String, String> = emptyMap(),
        timeoutMs: Long = HyExecRequest.DEFAULT_TIMEOUT_MS,
        keepAliveForeground: Boolean = false,
    ): HyNodeResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(File(cwd).isAbsolute && '\u0000' !in cwd) { "Absolute cwd required" }
        require(args.none { '\u0000' in it }) { "NUL in Node argument" }
        val entries = env.map { (key, value) ->
            require(key.isNotEmpty() && '=' !in key && '\u0000' !in key && '\u0000' !in value) {
                "Invalid Node environment entry"
            }
            "$key=$value"
        }.toTypedArray()
        // Bound both UTF-16 content and per-string Binder overhead.
        val units = (args.asSequence() + entries + cwd).sumOf { it.length.toLong() + 4 }
        require(units <= 128 * 1024) { "Node request exceeds IPC budget" }
        val request = HyNodeRequest(arrayOf("node", *args.toTypedArray()), cwd, entries, keepAliveForeground)
        return withTimeoutOrNull(timeoutMs) {
            singleProcess.withLock {
                execute(request) ?: HyNodeResult(127, "", "HyNode runtime unavailable", false)
            }
        } ?: HyNodeResult(124, "", "HyNode timed out", true)
    }

    private companion object {
        val singleProcess = Mutex()
    }
}

internal fun File.readNodeOutput(limit: Int = HyExecRequest.DEFAULT_MAX_OUTPUT_BYTES): String =
    inputStream().use { input ->
        val bytes = ByteArray(limit)
        var used = 0
        while (used < limit) {
            val count = input.read(bytes, used, limit - used)
            if (count == -1) break
            used += count
        }
        String(bytes, 0, used, Charsets.UTF_8)
    }

internal fun File.resolveNodeExit(code: Int): Int {
    if (code != 125 || !isFile) return code
    // A crash or interrupted write is not evidence of a successful exit.
    val text = readNodeOutput(4)
    if (text.length !in 1..3 || text.any { it !in '0'..'9' }) return code
    return text.toInt().takeIf { it <= 255 } ?: code
}

private class NodeBinding(private val context: Context) {
    suspend fun execute(request: HyNodeRequest): HyNodeResult? = withContext(Dispatchers.IO) {
        val stdout = File.createTempFile("hy-node-out", null, context.cacheDir)
        try {
            val stderr = File.createTempFile("hy-node-err", null, context.cacheDir)
            try {
                val payload = Bundle().apply {
                    putBoolean("keepAliveForeground", request.keepAliveForeground)
                    putStringArray("args", request.argv)
                    putString("cwd", request.cwd)
                    putStringArray("env", request.env)
                    putString("stdout", stdout.path)
                    putString("stderr", stderr.path)
                }
                val status = File(stdout.path + ".exit")
                try {
                    val code = invoke(payload) ?: return@withContext null
                    HyNodeResult(status.resolveNodeExit(code), stdout.readNodeOutput(), stderr.readNodeOutput(), false)
                } finally {
                    Files.deleteIfExists(status.toPath())
                }
            } finally {
                Files.deleteIfExists(stderr.toPath())
            }
        } finally {
            Files.deleteIfExists(stdout.toPath())
        }
    }

    private suspend fun invoke(payload: Bundle): Int? {
        val connected = CompletableDeferred<Messenger?>()
        val result = CompletableDeferred<Int?>()
        val disconnected = CompletableDeferred<Unit>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(Messenger(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                connected.complete(null)
                result.complete(125) // Recover process.exit status after disconnect, if recorded.
                disconnected.complete(Unit)
            }

            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                HyNodeProcessService.RESULT -> result.complete(message.arg1)
                HyNodeProcessService.UNAVAILABLE -> result.complete(null)
                else -> error("Unknown HyNode reply")
            }
            true
        })
        val intent = Intent(context, HyNodeProcessService::class.java)
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        try {
            if (!bound) return null
            val service = connected.await() ?: return null
            try {
                service.send(Message.obtain(null, HyNodeProcessService.RUN).apply {
                    data = payload
                    replyTo = reply
                })
                return result.await()
            } catch (_: RemoteException) {
                return null
            } finally {
                if (!disconnected.isCompleted) {
                    val action = if (result.isCompleted) HyNodeProcessService.FINISH else HyNodeProcessService.CANCEL
                    try {
                        service.send(Message.obtain(null, action))
                    } catch (_: RemoteException) {
                        disconnected.complete(Unit) // Binder died before the acknowledgement.
                    }
                    // Do not let another runner bind to the retiring VM.
                    withContext(NonCancellable) {
                        withTimeoutOrNull(2_000) { disconnected.await() }
                            ?: error("HyNode service failed to terminate")
                    }
                }
            }
        } finally {
            context.unbindService(connection)
        }
    }
}
