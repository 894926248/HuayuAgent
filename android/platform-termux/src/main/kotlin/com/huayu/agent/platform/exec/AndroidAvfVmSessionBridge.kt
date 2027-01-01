package com.huayu.agent.platform.exec

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Microdroid supplies the OS. Neither boot files nor commands are opened on the host. */
class AndroidAvfVmSessionBridge internal constructor(
    private val managerLookup: () -> Any?,
    private val openSession: suspend (Any, HyExecRequest) -> HyExecResult,
) : AvfVmSessionBridge {
    constructor(context: Context) : this(
        { lookupManager(context) },
        { manager, request -> withContext(Dispatchers.IO) { runVm(context, manager, request) } },
    )

    private val active = ConcurrentHashMap<Job, HyExecRequest>()

    override suspend fun execute(rootfs: File, request: HyExecRequest): HyExecResult {
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        fun failure(code: String) = HyExecResult(HyExecBackendKind.HyVm, 126, "", code, false, false, elapsed())
        return try {
            val manager = managerLookup() ?: return failure("HYVM_AVF_UNAVAILABLE")
            supervisorScope {
                val session = currentCoroutineContext().job
                active[session] = request
                try {
                    session.ensureActive()
                    openSession(manager, request).copy(durationMs = elapsed())
                } finally {
                    active.remove(session)
                }
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            failure("HYVM_CANCELLED")
        } catch (_: StartFailure) {
            failure("HYVM_VM_START_FAILED")
        } catch (_: SecurityException) {
            failure("HYVM_PERMISSION_REQUIRED")
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is Error && cause !is LinkageError) throw cause
            failure(if (cause is SecurityException) "HYVM_PERMISSION_REQUIRED" else BRIDGE_ERROR)
        } catch (_: ReflectiveOperationException) {
            failure(BRIDGE_ERROR)
        } catch (_: LinkageError) {
            failure(BRIDGE_ERROR)
        } catch (_: IOException) {
            failure(BRIDGE_ERROR)
        } catch (_: JSONException) {
            failure(BRIDGE_ERROR)
        }
    }

    override fun cancelActive(commandId: String?) {
        active.forEach { (job, request) -> if (commandId == null || commandId == request.commandId) job.cancel() }
    }

    internal class StartFailure : IOException()

    internal companion object {
        private const val AVF = "android.system.virtualmachine"
        private const val BRIDGE_ERROR = "HYVM_BRIDGE_UNAVAILABLE"
        private const val MAX_FRAME = 1 shl 20
        private const val PORT = 5678
        // A named VM has one lifecycle callback and one owner until close().
        private val lifecycle = Mutex()

        fun lookupManager(context: Context): Any? = try {
            context.getSystemService(Class.forName("$AVF.VirtualMachineManager"))
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }

        fun writeFrame(output: DataOutputStream, body: ByteArray) {
            if (body.size !in 1..MAX_FRAME) throw IOException("Invalid frame size")
            output.writeInt(body.size)
            output.write(body)
            output.flush()
        }

        fun readFrame(input: DataInputStream): String {
            val length = input.readInt()
            if (length !in 1..MAX_FRAME) throw IOException("Invalid frame size")
            val body = ByteArray(length)
            input.readFully(body)
            return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(body)).toString()
        }

        private fun connect(vm: Any): ParcelFileDescriptor {
            val method = vm.javaClass.methods.firstOrNull {
                it.name == "connectToVsockServer" && it.parameterTypes.singleOrNull() in listOf(Integer.TYPE, java.lang.Long.TYPE)
            } ?: throw NoSuchMethodException("connectToVsockServer")
            val port: Any = if (method.parameterTypes.single() == Integer.TYPE) PORT else PORT.toLong()
            return method.invoke(vm, port) as? ParcelFileDescriptor ?: throw IOException(BRIDGE_ERROR)
        }

        // The descriptor owns both streams. Shutdown wakes blocking reads and writes on cancellation.
        private suspend fun transact(vm: Any, message: JSONObject, id: String): JSONObject =
            suspendCancellableCoroutine { continuation ->
                Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                    continuation.resumeWith(runCatching {
                        connect(vm).use { socket ->
                            continuation.invokeOnCancellation {
                                try {
                                    Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
                                } catch (e: ErrnoException) {
                                    if (e.errno != OsConstants.ENOTCONN && e.errno != OsConstants.EBADF) throw e
                                } finally {
                                    socket.close()
                                }
                            }
                            continuation.context.ensureActive()
                            val fd = socket.fileDescriptor
                            writeFrame(DataOutputStream(FileOutputStream(fd)), message.toString().toByteArray())
                            val response = JSONObject(readFrame(DataInputStream(FileInputStream(fd))))
                            if (response.get("id") != id) throw IOException(BRIDGE_ERROR)
                            response
                        }
                    })
                }
            }

        private fun result(response: JSONObject, limit: Int): HyExecResult {
            fun flag(name: String) = response.get(name) as? Boolean ?: throw IOException(BRIDGE_ERROR)
            fun text(name: String) = response.get(name) as? String ?: throw IOException(BRIDGE_ERROR)
            val code = response.get("exitCode") as? Int ?: throw IOException(BRIDGE_ERROR)
            val timeout = flag("timedOut")
            val cancelled = flag("cancelled")
            val truncated = flag("truncated")
            if (response.has("errorCode") || flag("ok") != (code == 0) || (code == 0 && (timeout || cancelled))) {
                throw IOException(BRIDGE_ERROR)
            }
            val (out, a) = truncateOutputUtf8(text("stdout"), limit)
            val (err, b) = truncateOutputUtf8(text("stderr"), limit)
            return HyExecResult(HyExecBackendKind.HyVm, code, out, if (cancelled) "HYVM_CANCELLED" else err,
                truncated || a || b, timeout, 0)
        }

        private suspend fun runVm(context: Context, manager: Any, request: HyExecRequest) = lifecycle.withLock {
            val configType = Class.forName("$AVF.VirtualMachineConfig")
            val type = Class.forName("${configType.name}\$Builder")
            val builder = type.getConstructor(Context::class.java).newInstance(context)
            type.getMethod("setPayloadBinaryName", String::class.java).invoke(builder, "libhyvm_guest.so")
            type.getMethod("setProtectedVm", java.lang.Boolean.TYPE).invoke(builder, false)
            type.getMethod("setMemoryBytes", java.lang.Long.TYPE).invoke(builder, 512L shl 20)
            type.methods.firstOrNull { it.name == "setDebugLevel" && it.parameterTypes.singleOrNull() == Integer.TYPE }
                ?.invoke(builder, configType.getField("DEBUG_LEVEL_NONE").getInt(null))
            val config = type.getMethod("build").invoke(builder)
            val vm = try {
                manager.javaClass.getMethod("getOrCreate", String::class.java, configType)
                    .invoke(manager, "huayu_hyvm", config) ?: throw StartFailure()
            } catch (e: InvocationTargetException) {
                throwStart(e)
            }
            try {
                awaitReady(vm)
                val id = request.commandId ?: UUID.randomUUID().toString()
                fun message(op: String) = JSONObject().put("op", op).put("id", id)
                val ping = withTimeoutOrNull(HyExecRequest.DEFAULT_TIMEOUT_MS) { transact(vm, message("ping"), id) }
                if (ping == null || ping.get("ok") != true) throw IOException(BRIDGE_ERROR)
                val exec = message("exec").put("cmd", request.command).put("args", JSONArray(request.args))
                    .put("cwd", request.workingDir).put("env", JSONObject()).put("timeoutMs", request.timeoutMs)
                val budget = request.timeoutMs.coerceAtMost(Long.MAX_VALUE - HyExecRequest.DEFAULT_TIMEOUT_MS) + HyExecRequest.DEFAULT_TIMEOUT_MS
                try {
                    val reply = withTimeoutOrNull(budget) { transact(vm, exec, id) } ?: throw IOException(BRIDGE_ERROR)
                    result(reply, request.maxOutputBytes)
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(HyExecRequest.DEFAULT_TIMEOUT_MS) { transact(vm, message("cancel"), id) }
                    }
                    throw cancelled
                }
            } finally {
                vm.javaClass.getMethod("close").invoke(vm)
            }
        }

        private fun throwStart(error: InvocationTargetException): Nothing {
            val cause = error.targetException
            if (cause is SecurityException || cause is Error) throw cause
            throw StartFailure()
        }

        private suspend fun awaitReady(vm: Any) {
            val ready = CompletableDeferred<Boolean>()
            val callbackType = Class.forName("$AVF.VirtualMachineCallback")
            val callback = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.singleOrNull()
                    "toString" -> "HyVmCallback"
                    "onPayloadReady" -> ready.complete(true)
                    "onError", "onStopped", "onPayloadFinished" -> ready.complete(false)
                    else -> null
                }
            }
            try {
                vm.javaClass.getMethod("setCallback", Executor::class.java, callbackType)
                    .invoke(vm, Executor { it.run() }, callback)
                currentCoroutineContext().ensureActive()
                vm.javaClass.getMethod("run").invoke(vm)
            } catch (e: InvocationTargetException) {
                throwStart(e)
            }
            if (withTimeoutOrNull(HyExecRequest.DEFAULT_TIMEOUT_MS) { ready.await() } != true) throw StartFailure()
        }
    }
}
