package com.huayu.agent.platform.exec

import android.content.Context
import android.content.pm.PackageManager
import java.io.File
import java.io.IOException

/** Privileged implementation owns session lifetimes, request limits and concurrent cancellation. */
interface AvfVmSessionBridge {
    suspend fun execute(rootfs: File, request: HyExecRequest): HyExecResult
    /** Cancel matching active sessions only; null selects all. Idle cancellation is a no-op. */
    fun cancelActive(commandId: String?)
}

class AvfHyVmRunner(
    private val installer: HyRuntimeInstaller,
    private val extractor: HyRuntimeArchiveExtractor,
    private val permissionGranted: () -> Boolean,
    private val serviceAvailable: () -> Boolean,
    private val bridge: AvfVmSessionBridge? = null,
) : HyVmRunner {
    constructor(
        context: Context,
        installer: HyRuntimeInstaller,
        extractor: HyRuntimeArchiveExtractor,
        bridge: AvfVmSessionBridge? = null,
    ) : this(
        installer, extractor,
        permissionGranted = {
            listOf("MANAGE_VIRTUAL_MACHINE", "USE_CUSTOM_VIRTUAL_MACHINE").all {
                context.checkSelfPermission("android.permission.$it") == PackageManager.PERMISSION_GRANTED
            }
        },
        serviceAvailable = {
            try {
                val manager = Class.forName("android.system.virtualmachine.VirtualMachineManager")
                context.getSystemService(manager) != null
            } catch (_: ClassNotFoundException) {
                false
            } catch (_: LinkageError) {
                false
            }
        },
        bridge = bridge,
    )

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val start = System.nanoTime()
        fun failure(code: String) = HyExecResult(
            HyExecBackendKind.HyVm, 126, "", code, false, false, (System.nanoTime() - start) / 1_000_000,
        )
        val metadata = installer.loadInstalledMetadata() ?: return failure("HYVM_IMAGE_NOT_INSTALLED")
        val manifest = try {
            metadata.manifest()
        } catch (_: IllegalArgumentException) {
            return failure("HYVM_IMAGE_NOT_INSTALLED")
        }
        if (!installer.isImageReady(manifest)) return failure("HYVM_IMAGE_NOT_INSTALLED")
        val root = try {
            extractor.readyRoot(manifest.normalizedSha256)
        } catch (_: IOException) {
            return failure("HYVM_IMAGE_NOT_EXTRACTED")
        } ?: return failure("HYVM_IMAGE_NOT_EXTRACTED")
        return try {
            when {
                !permissionGranted() -> failure("HYVM_PERMISSION_REQUIRED")
                !serviceAvailable() || bridge == null -> failure("HYVM_AVF_UNAVAILABLE")
                else -> bridge.execute(root, request)
            }
        } catch (_: SecurityException) {
            failure("HYVM_PERMISSION_REQUIRED")
        } catch (_: android.os.RemoteException) {
            failure("HYVM_AVF_UNAVAILABLE")
        } catch (_: IOException) {
            failure("HYVM_AVF_UNAVAILABLE")
        }
    }

    override fun cancelActive(commandId: String?) {
        bridge?.cancelActive(commandId)
    }
}
