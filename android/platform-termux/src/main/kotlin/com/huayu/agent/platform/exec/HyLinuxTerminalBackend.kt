package com.huayu.agent.platform.exec

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

enum class HyLinuxTerminalState { NotInstalled, Disabled, InstalledNoLaunchIntent, ReadyToOpen }

data class HyLinuxTerminalStatus(
    val state: HyLinuxTerminalState,
    val packageName: String,
    val hasLaunchIntent: Boolean,
    val detail: String,
)

/** Launcher discovery only. An exported launcher is not a command execution bridge. */
object HyLinuxTerminalBackend {
    const val TERMINAL_PACKAGE = "com.android.virtualization.terminal"

    fun probe(context: Context): HyLinuxTerminalStatus {
        val info = try {
            context.packageManager.getApplicationInfo(TERMINAL_PACKAGE, PackageManager.MATCH_DISABLED_COMPONENTS)
        } catch (_: PackageManager.NameNotFoundException) {
            return probe(installed = false, enabled = false, hasLaunchIntent = false)
        }
        return probe(installed = true, enabled = info.enabled, hasLaunchIntent = launchIntent(context) != null)
    }

    fun probe(installed: Boolean, enabled: Boolean, hasLaunchIntent: Boolean): HyLinuxTerminalStatus {
        val state = when {
            !installed -> HyLinuxTerminalState.NotInstalled
            !enabled -> HyLinuxTerminalState.Disabled
            !hasLaunchIntent -> HyLinuxTerminalState.InstalledNoLaunchIntent
            else -> HyLinuxTerminalState.ReadyToOpen
        }
        val detail = when (state) {
            HyLinuxTerminalState.NotInstalled -> "Linux Terminal is not installed or not visible to this app."
            HyLinuxTerminalState.Disabled -> "Linux Terminal is disabled."
            HyLinuxTerminalState.InstalledNoLaunchIntent -> "Linux Terminal has no public launch intent."
            HyLinuxTerminalState.ReadyToOpen -> "Open Linux Terminal and run the setup command manually."
        }
        return HyLinuxTerminalStatus(state, TERMINAL_PACKAGE, hasLaunchIntent, detail)
    }

    fun launchIntent(context: Context): Intent? =
        context.packageManager.getLaunchIntentForPackage(TERMINAL_PACKAGE)

    /** Only copy catalog literals. Keep set -eu, umask and the EXIT trap inside a subshell. */
    fun installCommandFor(entry: HyCliCatalogEntry): String? {
        val official = HyCliCatalog.findById(entry.id) ?: return null
        if (official != entry || official.installMethod != HyCliInstallMethod.Script) return null
        return "(${official.staticDownloadCommand}; ${official.staticInstallCommand})"
    }
}
