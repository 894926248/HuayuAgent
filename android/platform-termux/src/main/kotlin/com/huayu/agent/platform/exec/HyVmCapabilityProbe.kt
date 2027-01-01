package com.huayu.agent.platform.exec

import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File

/**
 * Underlying hypervisor backend detected for Android native `AVF`.
 */
enum class HyVmHypervisorKind {
    /** Standard `pKVM` exposed via `/dev/kvm`. */
    Pkvm,

    /** Qualcomm Snapdragon 8 Gen 2~8 Elite `Gunyah` backend exposed via `/dev/gunyah`. */
    Gunyah,

    /** AVF reported supported by system property/feature, but device node could not be identified. */
    AvfUnknown,
}

/**
 * Raw host probe snapshot consumed by [HyVmCapabilityProbe.classify].
 */
data class HyVmProbeSnapshot(
    val sdkInt: Int,
    val systemPropertyValue: String,
    val hasVirtualizationFeature: Boolean,
    val hasKvmDevice: Boolean,
    val hasGunyahDevice: Boolean,
    val availableStorageBytes: Long,
    val hasAvfSystemFeature: Boolean = hasVirtualizationFeature,
    val hasVirtualizationTerminalPackage: Boolean = false,
)

/**
 * Structured capability classification for Android native `AVF / pKVM / Gunyah` (`crosvm` + `HyRuntime`).
 */
sealed interface HyVmCapability {
    val systemPropertyValue: String
    val hasVirtualizationFeature: Boolean
    /** Alias reflecting `PackageManager.hasSystemFeature("android.software.virtualization_framework")`. */
    val hasAvfSystemFeature: Boolean
        get() = hasVirtualizationFeature
    val sdkInt: Int
    val hasKvmDevice: Boolean
    val hasGunyahDevice: Boolean
    val availableStorageBytes: Long
    val requiredStorageBytes: Long

    /** True only when virtualization is supported AND free storage meets [requiredStorageBytes]. */
    val supported: Boolean
        get() = this is SupportedPkvm || this is SupportedGunyah || this is SupportedAvfUnknown

    data class SupportedPkvm(
        override val systemPropertyValue: String,
        override val hasVirtualizationFeature: Boolean,
        override val sdkInt: Int,
        override val hasKvmDevice: Boolean,
        override val hasGunyahDevice: Boolean,
        override val availableStorageBytes: Long,
        override val requiredStorageBytes: Long,
    ) : HyVmCapability

    data class SupportedGunyah(
        override val systemPropertyValue: String,
        override val hasVirtualizationFeature: Boolean,
        override val sdkInt: Int,
        override val hasKvmDevice: Boolean,
        override val hasGunyahDevice: Boolean,
        override val availableStorageBytes: Long,
        override val requiredStorageBytes: Long,
    ) : HyVmCapability

    data class SupportedAvfUnknown(
        override val systemPropertyValue: String,
        override val hasVirtualizationFeature: Boolean,
        override val sdkInt: Int,
        override val hasKvmDevice: Boolean,
        override val hasGunyahDevice: Boolean,
        override val availableStorageBytes: Long,
        override val requiredStorageBytes: Long,
    ) : HyVmCapability

    data class Unsupported(
        override val systemPropertyValue: String,
        override val hasVirtualizationFeature: Boolean,
        override val sdkInt: Int,
        override val hasKvmDevice: Boolean,
        override val hasGunyahDevice: Boolean,
        override val availableStorageBytes: Long,
        override val requiredStorageBytes: Long,
        val reasonCode: String,
    ) : HyVmCapability

    data class InsufficientStorage(
        override val systemPropertyValue: String,
        override val hasVirtualizationFeature: Boolean,
        override val sdkInt: Int,
        override val hasKvmDevice: Boolean,
        override val hasGunyahDevice: Boolean,
        override val availableStorageBytes: Long,
        override val requiredStorageBytes: Long,
        val hypervisorHint: HyVmHypervisorKind,
    ) : HyVmCapability
}

/**
 * Probes Android native virtualization (`ro.virtualization.supported`, `/dev/kvm`, `/dev/gunyah`,
 * Android SDK level, virtualization system feature, and free storage bytes via `StatFs`).
 */
object HyVmCapabilityProbe {
    const val PROP_VIRTUALIZATION_SUPPORTED: String = "ro.virtualization.supported"
    const val FEATURE_VIRTUALIZATION_FRAMEWORK: String =
        "android.software.virtualization_framework"
    const val PACKAGE_VIRTUALIZATION_TERMINAL: String =
        "com.android.virtualization.terminal"
    const val DEV_KVM_PATH: String = "/dev/kvm"
    const val DEV_GUNYAH_PATH: String = "/dev/gunyah"
    const val MIN_AVF_SDK_INT: Int = 34 // Android 14 (UPSIDE_DOWN_CAKE)
    const val DEFAULT_REQUIRED_STORAGE_BYTES: Long = 1_536L * 1024L * 1024L // 1.5 GiB

    const val REASON_NOT_SUPPORTED: String = "HYVM_AVF_NOT_SUPPORTED"
    const val REASON_SDK_TOO_OLD: String = "HYVM_SDK_TOO_OLD"
    const val REASON_INSUFFICIENT_STORAGE: String = "HYVM_INSUFFICIENT_STORAGE"

    /**
     * Pure JVM classifier converting a [HyVmProbeSnapshot] into a structured [HyVmCapability].
     */
    fun classify(
        snapshot: HyVmProbeSnapshot,
        requiredStorageBytes: Long = DEFAULT_REQUIRED_STORAGE_BYTES,
    ): HyVmCapability {
        require(requiredStorageBytes >= 0L) {
            "requiredStorageBytes must be non-negative"
        }
        val trimmedProp = snapshot.systemPropertyValue.trim()
        val propSupported = trimmedProp.equals("1", ignoreCase = true) ||
            trimmedProp.equals("true", ignoreCase = true)
        val effectiveAvfFeature = snapshot.hasVirtualizationFeature || snapshot.hasAvfSystemFeature
        val hasAnySignal = propSupported ||
            effectiveAvfFeature ||
            snapshot.hasVirtualizationTerminalPackage ||
            snapshot.hasKvmDevice ||
            snapshot.hasGunyahDevice

        if (!hasAnySignal) {
            return HyVmCapability.Unsupported(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
                reasonCode = REASON_NOT_SUPPORTED,
            )
        }

        if (snapshot.sdkInt < MIN_AVF_SDK_INT) {
            return HyVmCapability.Unsupported(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
                reasonCode = REASON_SDK_TOO_OLD,
            )
        }

        val hypervisorKind = when {
            snapshot.hasGunyahDevice && !snapshot.hasKvmDevice -> HyVmHypervisorKind.Gunyah
            snapshot.hasKvmDevice -> HyVmHypervisorKind.Pkvm
            else -> HyVmHypervisorKind.AvfUnknown
        }

        if (snapshot.availableStorageBytes < requiredStorageBytes) {
            return HyVmCapability.InsufficientStorage(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
                hypervisorHint = hypervisorKind,
            )
        }

        return when (hypervisorKind) {
            HyVmHypervisorKind.Pkvm -> HyVmCapability.SupportedPkvm(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
            )

            HyVmHypervisorKind.Gunyah -> HyVmCapability.SupportedGunyah(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
            )

            HyVmHypervisorKind.AvfUnknown -> HyVmCapability.SupportedAvfUnknown(
                systemPropertyValue = trimmedProp,
                hasVirtualizationFeature = effectiveAvfFeature,
                sdkInt = snapshot.sdkInt,
                hasKvmDevice = snapshot.hasKvmDevice,
                hasGunyahDevice = snapshot.hasGunyahDevice,
                availableStorageBytes = snapshot.availableStorageBytes,
                requiredStorageBytes = requiredStorageBytes,
            )
        }
    }

    /**
     * Injectable probe entry point usable in pure JVM tests without Android runtime classes.
     */
    fun probe(
        sdkInt: Int,
        propertyReader: (String) -> String,
        hasVirtualizationFeature: () -> Boolean,
        deviceExists: (String) -> Boolean,
        availableStorageBytesProvider: () -> Long,
        requiredStorageBytes: Long = DEFAULT_REQUIRED_STORAGE_BYTES,
        hasAvfSystemFeature: (() -> Boolean)? = null,
        hasVirtualizationTerminalPackage: () -> Boolean = { false },
    ): HyVmCapability {
        val propValue = runCatching { propertyReader(PROP_VIRTUALIZATION_SUPPORTED) }
            .getOrDefault("")
            .trim()
        val hasFeature = if (sdkInt >= MIN_AVF_SDK_INT) {
            runCatching { hasVirtualizationFeature() }.getOrDefault(false)
        } else {
            false
        }
        val hasAvfFeature = if (sdkInt >= MIN_AVF_SDK_INT) {
            hasAvfSystemFeature?.let { runCatching { it() }.getOrDefault(false) } ?: hasFeature
        } else {
            false
        }
        val hasTerminalPackage = if (sdkInt >= MIN_AVF_SDK_INT) {
            runCatching { hasVirtualizationTerminalPackage() }.getOrDefault(false)
        } else {
            false
        }
        val hasKvm = runCatching { deviceExists(DEV_KVM_PATH) }.getOrDefault(false)
        val hasGunyah = runCatching { deviceExists(DEV_GUNYAH_PATH) }.getOrDefault(false)
        val availableBytes = runCatching { availableStorageBytesProvider() }.getOrDefault(-1L)

        return classify(
            snapshot = HyVmProbeSnapshot(
                sdkInt = sdkInt,
                systemPropertyValue = propValue,
                hasVirtualizationFeature = hasFeature,
                hasKvmDevice = hasKvm,
                hasGunyahDevice = hasGunyah,
                availableStorageBytes = availableBytes,
                hasAvfSystemFeature = hasAvfFeature,
                hasVirtualizationTerminalPackage = hasTerminalPackage,
            ),
            requiredStorageBytes = requiredStorageBytes,
        )
    }

    /**
     * Android runtime probe reading `SystemProperties`, `/dev/kvm`, `/dev/gunyah`,
     * `Build.VERSION.SDK_INT`, `PackageManager` (`android.software.virtualization_framework`
     * and `com.android.virtualization.terminal`), and `StatFs`.
     */
    fun probeFromContext(
        context: Context,
        storageDir: File? = context.filesDir,
        requiredStorageBytes: Long = DEFAULT_REQUIRED_STORAGE_BYTES,
        propertyReader: (String) -> String = ::readSystemProperty,
    ): HyVmCapability = probe(
        sdkInt = Build.VERSION.SDK_INT,
        propertyReader = propertyReader,
        hasVirtualizationFeature = {
            context.packageManager.hasSystemFeature(FEATURE_VIRTUALIZATION_FRAMEWORK)
        },
        deviceExists = { path -> File(path).exists() },
        availableStorageBytesProvider = { readAvailableBytes(storageDir) },
        requiredStorageBytes = requiredStorageBytes,
        hasVirtualizationTerminalPackage = {
            hasPackageInstalled(context, PACKAGE_VIRTUALIZATION_TERMINAL)
        },
    )

    private fun hasPackageInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Throwable) {
        false
    }

    private fun readAvailableBytes(storageDir: File?): Long {
        val target = storageDir ?: return -1L
        val existing = if (target.exists()) target else target.parentFile ?: return -1L
        return runCatching { StatFs(existing.absolutePath).availableBytes }.getOrDefault(-1L)
    }

    internal fun readSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String).orEmpty()
    }.getOrDefault("")
}
