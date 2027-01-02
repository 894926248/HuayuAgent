package com.huayu.agent.platform.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyLinuxTerminalBackendTest {
    @Test
    fun probeSeparatesPackageVisibilityEnablementAndLauncherAvailability() {
        val backend = HyLinuxTerminalBackend
        val missing = backend.probe(installed = false, enabled = false, hasLaunchIntent = false)
        assertEquals(HyLinuxTerminalState.NotInstalled, missing.state)
        assertFalse(missing.hasLaunchIntent)
        val disabled = backend.probe(installed = true, enabled = false, hasLaunchIntent = false)
        assertEquals(HyLinuxTerminalState.Disabled, disabled.state)
        assertEquals(HyLinuxTerminalState.Disabled, backend.probe(true, false, true).state)
        val hidden = backend.probe(installed = true, enabled = true, hasLaunchIntent = false)
        assertEquals(HyLinuxTerminalState.InstalledNoLaunchIntent, hidden.state)
        assertFalse(hidden.hasLaunchIntent)
        val ready = backend.probe(installed = true, enabled = true, hasLaunchIntent = true)
        assertEquals(HyLinuxTerminalState.ReadyToOpen, ready.state)
        assertTrue(ready.hasLaunchIntent)
        assertTrue(ready.detail.contains("manually"))
        for (status in listOf(missing, disabled, hidden, ready)) {
            assertEquals("com.android.virtualization.terminal", status.packageName)
            assertTrue(status.detail.isNotBlank())
        }
    }

    @Test
    fun manualSetupUsesOnlyTheTwoOfficialScriptSteps() {
        for (entry in HyCliCatalog.entries) {
            val command = HyLinuxTerminalBackend.installCommandFor(entry)
            if (entry.id in setOf("gemini", "codex")) {
                assertNull(command)
            } else {
                assertEquals("(${entry.staticDownloadCommand}; ${entry.staticInstallCommand})", command)
                assertTrue(requireNotNull(command).contains(entry.officialUrl))
            }
        }
    }

    @Test
    fun rejectsUnknownIdsAndTamperedCopiesEvenWithAnOfficialId() {
        val entry = requireNotNull(HyCliCatalog.findById("claude"))
        for (forged in listOf(
            entry.copy(id = "unknown"),
            entry.copy(officialUrl = "https://example.org/install"),
            entry.copy(staticDownloadCommand = "echo injected"),
            entry.copy(staticInstallCommand = "${entry.staticInstallCommand}\necho injected"),
        )) {
            assertNull(HyLinuxTerminalBackend.installCommandFor(forged))
        }
    }
}
