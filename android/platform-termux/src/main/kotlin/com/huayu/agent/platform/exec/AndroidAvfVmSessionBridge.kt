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
import java.util.Base64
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
    private val openSession: suspend (Any, File, HyExecRequest) -> HyExecResult,
) : AvfVmSessionBridge {
    constructor(context: Context) : this(
        { lookupManager(context) },
        { manager, root, request -> withContext(Dispatchers.IO) { runVm(context, manager, root, request) } },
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
                    openSession(manager, rootfs, request).copy(durationMs = elapsed())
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

    internal open class StartFailure : IOException()
    internal class PayloadChanged : StartFailure()

    internal companion object {
        private const val AVF = "android.system.virtualmachine"
        private const val BRIDGE_ERROR = "HYVM_BRIDGE_UNAVAILABLE"
        private const val MAX_FRAME = 1 shl 20
        private const val PORT = 5678L
        private const val VM_NAME = "huayu_hyvm"
        private const val PING_ATTEMPTS = 5
        private const val RETRY_MS = 100L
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
            // Android 17 connectToVsockServer(long) starts Binder RPC, not a raw stream.
            val method = vm.javaClass.getMethod("connectVsock", java.lang.Long.TYPE)
            if (method.returnType != ParcelFileDescriptor::class.java) throw NoSuchMethodException("connectVsock")
            try {
                return method.invoke(vm, PORT) as? ParcelFileDescriptor ?: throw IOException(BRIDGE_ERROR)
            } catch (error: InvocationTargetException) {
                val cause = error.targetException
                android.util.Log.w("HyVm", "connectVsock: ${cause.javaClass.name}, refused=${isNotListening(cause)}")
                throw error
            }
        }

        internal suspend fun <T> initialPing(attempt: suspend () -> T): T {
            repeat(PING_ATTEMPTS - 1) {
                try {
                    return attempt()
                } catch (error: InvocationTargetException) {
                    if (!isNotListening(error.targetException)) throw error
                    delay(RETRY_MS)
                }
            }
            return attempt()
        }

        // AVF wraps service errors in VirtualMachineException; never log raw service text.
        private fun isNotListening(error: Throwable) = generateSequence(error) { it.cause }.any {
            (it is ErrnoException && it.errno == OsConstants.ECONNREFUSED) ||
                it.message?.contains("ECONNREFUSED") == true ||
                it.message?.contains("Connection refused", ignoreCase = true) == true
        }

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
            val error = if (response.has("errorCode")) text("errorCode") else null
            if (flag("ok") != (code == 0) || (code == 0 && (timeout || cancelled || error != null))) {
                throw IOException(BRIDGE_ERROR)
            }
            return guestResult(code, text("stdout"), text("stderr"), error, cancelled, timeout, truncated, limit)
        }

        internal fun guestResult(code: Int, stdout: String, stderr: String, error: String?, cancelled: Boolean,
                                 timeout: Boolean, truncated: Boolean, limit: Int): HyExecResult {
            val detail = when {
                cancelled -> "HYVM_CANCELLED"
                error == null -> stderr
                stderr.isEmpty() -> error
                else -> "$error: $stderr"
            }
            val (out, a) = truncateOutputUtf8(stdout, limit)
            val (err, b) = truncateOutputUtf8(detail, limit)
            return HyExecResult(HyExecBackendKind.HyVm, code, out, err, truncated || a || b, timeout, 0)
        }

        internal suspend fun streamArchive(archive: File, size: Long, send: suspend (Long, String, Boolean) -> HyExecResult?): HyExecResult? {
            val buffer = ByteArray(256 shl 10)
            DataInputStream(archive.inputStream()).use { input ->
                var offset = 0L
                while (offset < size) {
                    currentCoroutineContext().ensureActive()
                    val count = minOf(buffer.size.toLong(), size - offset).toInt()
                    input.readFully(buffer, 0, count)
                    val finish = offset + count == size
                    if (finish && input.read() != -1) throw IOException("HyRuntime size changed")
                    val data = Base64.getEncoder().encodeToString(if (count == buffer.size) buffer else buffer.copyOf(count))
                    send(offset, data, finish)?.let { return it }
                    offset += count
                }
            }
            return null
        }

        private suspend fun sync(vm: Any, root: File, id: String, limit: Int): HyExecResult? {
            val installer = HyRuntimeInstaller(requireNotNull(root.parentFile))
            val metadata = installer.loadInstalledMetadata() ?: throw IOException("Missing HyRuntime metadata")
            val manifest = metadata.manifest()
            val sha = manifest.normalizedSha256
            fun message(op: String) = JSONObject().put("op", op).put("id", id)
            suspend fun exchange(body: JSONObject) = withTimeoutOrNull(HyExecRequest.DEFAULT_TIMEOUT_MS) {
                transact(vm, body, id)
            } ?: throw IOException("HyRuntime sync timeout")
            val status = exchange(message("rootfs_status"))
            if (status.get("ok") != true) return result(status, limit)
            val ready = status.get("ready") as? Boolean ?: throw IOException(BRIDGE_ERROR)
            if (ready && status.get("sha256") == sha) return null
            return streamArchive(installer.resolveTargetFile(manifest), manifest.compressedSizeBytes) { offset, data, finish ->
                val reply = exchange(message("rootfs_put_chunk").put("sha256", sha).put("offset", offset)
                    .put("totalSize", manifest.compressedSizeBytes).put("dataBase64", data).put("finish", finish))
                if (reply.get("ok") == true) null else result(reply, limit)
            }
        }

        private suspend fun runVm(context: Context, manager: Any, root: File, request: HyExecRequest) = lifecycle.withLock {
            withPayloadRecovery(manager) { runVmOnce(context, manager, root, request) }
        }

        internal suspend fun <T> withPayloadRecovery(manager: Any, boot: suspend () -> T): T {
            return try {
                boot()
            } catch (_: PayloadChanged) {
                // runVmOnce has closed the old handle. Never delete on generic startup failures.
                currentCoroutineContext().ensureActive()
                manager.javaClass.getMethod("delete", String::class.java).invoke(manager, VM_NAME)
                boot()
            }
        }

        private suspend fun runVmOnce(context: Context, manager: Any, root: File, request: HyExecRequest): HyExecResult {
            val configType = Class.forName("$AVF.VirtualMachineConfig")
            val type = Class.forName("${configType.name}\$Builder")
            val builder = type.getConstructor(Context::class.java).newInstance(context)
            type.getMethod("setPayloadBinaryName", String::class.java).invoke(builder, "libhyvm_guest.so")
            type.getMethod("setProtectedVm", java.lang.Boolean.TYPE).invoke(builder, false)
            type.getMethod("setMemoryBytes", java.lang.Long.TYPE).invoke(builder, 512L shl 20)
            type.methods.firstOrNull {
                it.name == "setEncryptedStorageBytes" && it.parameterTypes.singleOrNull() == java.lang.Long.TYPE
            }?.invoke(builder, 256L shl 20)
            type.methods.firstOrNull { it.name == "setDebugLevel" && it.parameterTypes.singleOrNull() == Integer.TYPE }
                ?.invoke(builder, configType.getField("DEBUG_LEVEL_NONE").getInt(null))
            val config = type.getMethod("build").invoke(builder)
            val vm = try {
                manager.javaClass.getMethod("getOrCreate", String::class.java, configType)
                    .invoke(manager, VM_NAME, config) ?: throw StartFailure()
            } catch (e: InvocationTargetException) {
                throwStart(e)
            }
            try {
                awaitReady(vm)
                val id = request.commandId ?: UUID.randomUUID().toString()
                fun message(op: String) = JSONObject().put("op", op).put("id", id)
                val ping = withTimeoutOrNull(HyExecRequest.DEFAULT_TIMEOUT_MS) {
                    initialPing { transact(vm, message("ping"), id) }
                }
                if (ping == null || ping.get("ok") != true) throw IOException(BRIDGE_ERROR)
                sync(vm, root, id, request.maxOutputBytes)?.let { return it }
                val exec = message("exec").put("cmd", request.command).put("args", JSONArray(request.args))
                    .put("cwd", request.workingDir).put("env", JSONObject()).put("timeoutMs", request.timeoutMs)
                val budget = request.timeoutMs.coerceAtMost(Long.MAX_VALUE - HyExecRequest.DEFAULT_TIMEOUT_MS) + HyExecRequest.DEFAULT_TIMEOUT_MS
                try {
                    val reply = withTimeoutOrNull(budget) { transact(vm, exec, id) } ?: throw IOException(BRIDGE_ERROR)
                    return result(reply, request.maxOutputBytes)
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

        internal fun callbackFailure(code: Int): StartFailure =
            if (code == 2 /* VirtualMachineCallback.ERROR_PAYLOAD_CHANGED */) PayloadChanged() else StartFailure()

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
                    "onError" -> ready.completeExceptionally(callbackFailure(args!![1] as Int))
                    "onStopped", "onPayloadFinished" -> ready.complete(false)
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
