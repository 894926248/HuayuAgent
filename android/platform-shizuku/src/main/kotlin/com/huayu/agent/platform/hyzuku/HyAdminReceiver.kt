package com.huayu.agent.platform.hyzuku

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Official Android `DeviceAdminReceiver` backing the built-in `Hyzuku` Device Owner mode.
 *
 * Uses strictly Android platform APIs with zero external privilege-app probing and zero
 * copyleft source dependencies.
 */
class HyAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
    }

    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, HyAdminReceiver::class.java)
    }
}

/**
 * Read/control snapshot over Android's official [DevicePolicyManager] for [HyAdminReceiver].
 */
data class DeviceOwnerStatus(
    val isAdminActive: Boolean,
    val isDeviceOwner: Boolean,
    val isProfileOwner: Boolean,
) {
    val supportsPermissionPolicy: Boolean
        get() = isDeviceOwner

    val supportsPackageSuspension: Boolean
        get() = isDeviceOwner
}

/**
 * Pure-JVM testable gateway encapsulating official [DevicePolicyManager] operations.
 */
interface DevicePolicyGateway {
    fun queryStatus(): DeviceOwnerStatus
    fun setPermissionGrantState(
        targetPackage: String,
        permission: String,
        granted: Boolean,
    ): Boolean
    fun isPackageSuspended(targetPackage: String): Boolean
    fun setPackageSuspended(targetPackage: String, suspended: Boolean): Boolean
}

/**
 * Default Android implementation backed strictly by official [DevicePolicyManager] APIs.
 */
class AndroidDevicePolicyGateway(
    private val context: Context,
    private val policyManager: DevicePolicyManager? =
        context.getSystemService(DevicePolicyManager::class.java),
) : DevicePolicyGateway {
    private val adminComponent: ComponentName
        get() = HyAdminReceiver.componentName(context)

    override fun queryStatus(): DeviceOwnerStatus {
        val manager = policyManager ?: return DeviceOwnerStatus(
            isAdminActive = false,
            isDeviceOwner = false,
            isProfileOwner = false,
        )
        val pkg = context.packageName
        return DeviceOwnerStatus(
            isAdminActive = manager.isAdminActive(adminComponent),
            isDeviceOwner = manager.isDeviceOwnerApp(pkg),
            isProfileOwner = manager.isProfileOwnerApp(pkg),
        )
    }

    override fun setPermissionGrantState(
        targetPackage: String,
        permission: String,
        granted: Boolean,
    ): Boolean {
        val manager = policyManager ?: return false
        if (!manager.isDeviceOwnerApp(context.packageName)) return false
        if (targetPackage.isBlank() || permission.isBlank()) return false
        val grantState = if (granted) {
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        } else {
            DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
        }
        return runCatching {
            manager.setPermissionGrantState(adminComponent, targetPackage, permission, grantState)
        }.getOrDefault(false)
    }

    override fun isPackageSuspended(targetPackage: String): Boolean {
        val manager = policyManager ?: return false
        if (!manager.isDeviceOwnerApp(context.packageName)) return false
        if (targetPackage.isBlank()) return false
        return runCatching {
            manager.isPackageSuspended(adminComponent, targetPackage)
        }.getOrDefault(false)
    }

    override fun setPackageSuspended(targetPackage: String, suspended: Boolean): Boolean {
        val manager = policyManager ?: return false
        if (!manager.isDeviceOwnerApp(context.packageName)) return false
        if (targetPackage.isBlank()) return false
        return runCatching {
            val failed = manager.setPackagesSuspended(adminComponent, arrayOf(targetPackage), suspended)
            failed.isEmpty()
        }.getOrDefault(false)
    }
}

/**
 * Read/control façade over Android's official [DevicePolicyManager] for [HyAdminReceiver].
 */
class HyDeviceOwnerController(
    private val gateway: DevicePolicyGateway,
) {
    constructor(
        context: Context,
        policyManager: DevicePolicyManager? =
            context.getSystemService(DevicePolicyManager::class.java),
    ) : this(
        gateway = AndroidDevicePolicyGateway(context.applicationContext, policyManager),
    )

    fun queryStatus(): DeviceOwnerStatus = gateway.queryStatus()

    fun isDeviceOwnerReady(): Boolean = queryStatus().isDeviceOwner

    fun queryCapabilities(): Set<PrivilegeCapability> {
        val status = queryStatus()
        if (!status.isDeviceOwner) return setOf(PrivilegeCapability.DEVICE_STATUS)
        return setOf(
            PrivilegeCapability.DEVICE_STATUS,
            PrivilegeCapability.POLICY_PERMISSION_GRANT,
            PrivilegeCapability.POLICY_PACKAGE_SUSPEND,
        )
    }

    /**
     * Grants or resets a runtime permission via official [DevicePolicyManager.setPermissionGrantState]
     * when holding Device Owner status. Never invokes shell hacks or hidden APIs.
     */
    fun setRuntimePermissionGranted(
        targetPackage: String,
        permission: String,
        granted: Boolean,
    ): Boolean {
        if (targetPackage.isBlank() || permission.isBlank()) return false
        return gateway.setPermissionGrantState(targetPackage, permission, granted)
    }

    /**
     * Queries whether a package is suspended under official Device Owner policy.
     */
    fun isPackageSuspended(targetPackage: String): Boolean {
        if (targetPackage.isBlank()) return false
        return gateway.isPackageSuspended(targetPackage)
    }

    /**
     * Suspends or unsuspends a package via official [DevicePolicyManager.setPackagesSuspended]
     * when holding Device Owner status.
     */
    fun setPackageSuspended(targetPackage: String, suspended: Boolean): Boolean {
        if (targetPackage.isBlank()) return false
        return gateway.setPackageSuspended(targetPackage, suspended)
    }
}
