package com.huayu.agent.platform.exec

import android.content.Context
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/** AVF is optional even on recent devices. Never resolve its classes at app startup. */
class AndroidAvfVmSessionBridge internal constructor(
    private val managerLookup: () -> Any?,
    private val openSession: suspend (Any, Guest) -> Unit,
) : AvfVmSessionBridge {
    constructor(context: Context) : this(
        managerLookup = { lookupManager(context) },
        openSession = { manager, guest ->
            withContext(Dispatchers.IO) { createSession(context, manager, guest) }
        },
    )

    internal data class Guest(val kernel: File, val initrd: File)

    private val active = mutableMapOf<Job, String?>()

    override suspend fun execute(rootfs: File, request: HyExecRequest): HyExecResult {
        val start = System.nanoTime()
        fun failure(code: String) = HyExecResult(
            HyExecBackendKind.HyVm, 126, "", code, false, false, (System.nanoTime() - start) / 1_000_000,
        )
        val manager = try {
            managerLookup()
        } catch (_: SecurityException) {
            return failure("HYVM_PERMISSION_REQUIRED")
        } catch (_: LinkageError) {
            null
        } ?: return failure("HYVM_AVF_UNAVAILABLE")

        return try {
            val guest = findGuest(rootfs) ?: return failure("HYVM_KERNEL_MISSING")
            supervisorScope {
                val session = currentCoroutineContext().job
                synchronized(active) { active[session] = request.commandId }
                try {
                    session.ensureActive()
                    openSession(manager, guest)
                } finally {
                    synchronized(active) { active.remove(session) }
                }
            }
            // AVF creation alone is not execution: HyRuntime has no guest command protocol yet.
            failure("HYVM_BRIDGE_UNAVAILABLE")
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive() // Preserve cancellation from the caller.
            failure("HYVM_CANCELLED")
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is Error && cause !is LinkageError) throw cause
            failure("HYVM_BRIDGE_UNAVAILABLE")
        } catch (_: ReflectiveOperationException) {
            failure("HYVM_BRIDGE_UNAVAILABLE")
        } catch (_: LinkageError) {
            failure("HYVM_BRIDGE_UNAVAILABLE")
        } catch (_: SecurityException) {
            failure("HYVM_BRIDGE_UNAVAILABLE")
        } catch (_: IOException) {
            failure("HYVM_BRIDGE_UNAVAILABLE")
        }
    }

    override fun cancelActive(commandId: String?) {
        val sessions = synchronized(active) {
            active.filterValues { commandId == null || commandId == it }.keys
        }
        sessions.forEach { it.cancel() }
    }

    private fun findGuest(rootfs: File): Guest? {
        val root = rootfs.canonicalFile
        fun artifact(path: String): File? = File(root, path).canonicalFile.takeIf {
            it.toPath().startsWith(root.toPath()) && it.isFile && it.length() > 0
        }
        val kernel = artifact("boot/Image") ?: artifact("boot/vmlinuz") ?: return null
        val initrd = artifact("boot/initrd.img") ?: return null
        return Guest(kernel, initrd)
    }

    internal companion object {
        private const val AVF = "android.system.virtualmachine"

        fun lookupManager(context: Context): Any? = try {
            context.getSystemService(Class.forName("$AVF.VirtualMachineManager"))
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }

        private suspend fun createSession(context: Context, manager: Any, guest: Guest) {
            val configType = Class.forName("$AVF.VirtualMachineConfig")
            val imageType = Class.forName("$AVF.VirtualMachineCustomImageConfig")
            val imageBuilder = Class.forName("${imageType.name}\$Builder")
            val image = imageBuilder.getConstructor().newInstance()
            imageBuilder.getMethod("setKernelPath", String::class.java).invoke(image, guest.kernel.path)
            imageBuilder.getMethod("setInitrdPath", String::class.java).invoke(image, guest.initrd.path)
            val configBuilder = Class.forName("${configType.name}\$Builder")
            val builder = configBuilder.getConstructor(Context::class.java).newInstance(context)
            configBuilder.getMethod("setCustomImageConfig", imageType)
                .invoke(builder, imageBuilder.getMethod("build").invoke(image))
            configBuilder.getMethod("setProtectedVm", Boolean::class.javaPrimitiveType).invoke(builder, true)
            val config = configBuilder.getMethod("build").invoke(builder)

            val create = manager.javaClass.getMethod("create", String::class.java, configType)
            val delete = manager.javaClass.getMethod("delete", String::class.java)
            val close = create.returnType.getMethod("close")
            val name = "hyvm-${UUID.randomUUID()}"
            currentCoroutineContext().ensureActive()
            val vm = create.invoke(manager, name, config)
            try {
                currentCoroutineContext().ensureActive()
                // Do not boot an unaddressable guest or invent a vsock port/wire protocol.
                create.returnType.getMethod("connectVsock", Long::class.javaPrimitiveType)
            } finally {
                try {
                    close.invoke(vm)
                } finally {
                    delete.invoke(manager, name)
                }
            }
        }
    }
}
