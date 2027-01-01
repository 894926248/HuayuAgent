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

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
    }

    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, HyAdminReceiver::class.java)
    }
}

/**
 * Read/control façade over Android's official [DevicePolicyManager] for [HyAdminReceiver].
 */
data class DeviceOwnerStatus(
    val isAdminActive: Boolean,
    val isDeviceOwner: Boolean,
    val isProfileOwner: Boolean,
)

class HyDeviceOwnerController(
    private val context: Context,
    private val policyManager: DevicePolicyManager? =
        context.getSystemService(DevicePolicyManager::class.java),
) {
    private val adminComponent: ComponentName
        get() = HyAdminReceiver.componentName(context)

    fun queryStatus(): DeviceOwnerStatus {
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

    fun isDeviceOwnerReady(): Boolean = queryStatus().isDeviceOwner

    /**
     * Grants a runtime permission via official [DevicePolicyManager.setPermissionGrantState]
     * when holding Device Owner status. Never invokes shell hacks or hidden APIs.
     */
    fun setRuntimePermissionGranted(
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

    /**
     * Queries whether a package is suspended under official Device Owner policy.
     */
    fun isPackageSuspended(targetPackage: String): Boolean {
        val manager = policyManager ?: return false
        if (!manager.isDeviceOwnerApp(context.packageName)) return false
        if (targetPackage.isBlank()) return false
        return runCatching {
            manager.isPackageSuspended(adminComponent, targetPackage)
        }.getOrDefault(false)
    }
}
