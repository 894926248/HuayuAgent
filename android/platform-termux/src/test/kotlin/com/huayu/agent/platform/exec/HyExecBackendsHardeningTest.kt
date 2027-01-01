package com.huayu.agent.platform.exec

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HyExecBackendsHardeningTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    // --- HySandboxBackend ---

    @Test
    fun sandboxSpecDefaultsToZeroPermissionsAndEnforcesLimits() {
        val spec = HyWasmSandboxSpec()
        assertTrue(spec.isDefaultDeny())
        assertFalse(spec.allowNetwork)
        assertFalse(spec.allowClock)
        assertFalse(spec.allowRandom)
        assertTrue(spec.readOnlyPreopens.isEmpty())
        assertTrue(spec.allowedEnvKeys.isEmpty())

        assertThrowsIllegalArg { HyWasmSandboxSpec(fuelLimit = 0L) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(fuelLimit = HyWasmSandboxSpec.MAX_FUEL_LIMIT + 1L) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(maxMemoryBytes = HyWasmSandboxSpec.MAX_MEMORY_BYTES + 1L) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(maxTimeoutMs = HyWasmSandboxSpec.MAX_TIMEOUT_MS + 1L) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(readOnlyPreopens = listOf("/proc/self")) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(readOnlyPreopens = listOf("/workspace/../etc")) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(allowedEnvKeys = setOf("LD_PRELOAD")) }
        assertThrowsIllegalArg { HyWasmSandboxSpec(allowedEnvKeys = setOf("BAD-KEY")) }
    }

    @Test
    fun sandboxBackendDeniesUnpreopenedWorkdirAndEnforcesTimeout() = runTest {
        var cancelledId: String? = null
        val slowRunner = object : HyWasmRunner {
            override suspend fun probeVersion(): String = "wasmtime/27"
            override suspend fun runModule(request: HyExecRequest, spec: HyWasmSandboxSpec): HyExecResult {
                delay(500L)
                return HyExecResult(HyExecBackendKind.HySandbox, 0, "late", "", false, false, 500L)
            }
            override fun cancelActive(commandId: String?) {
                cancelledId = commandId
            }
        }

        val backend = HySandboxBackend(
            defaultSpec = HyWasmSandboxSpec(maxTimeoutMs = 50L),
            wasmRunner = slowRunner,
        )

        val denied = backend.execute(HyExecRequest(command = "mod.wasm", workingDir = "/workspace"))
        assertEquals(126, denied.exitCode)
        assertEquals("HYSANDBOX_CAPABILITY_DENIED", denied.stderr)

        val nulArg = backend.execute(HyExecRequest(command = "mod.wasm", args = listOf("a\u0000b")))
        assertEquals("HYSANDBOX_INVALID_REQUEST", nulArg.stderr)

        val timedOut = backend.execute(
            HyExecRequest(command = "mod.wasm", commandId = "cmd-42", timeoutMs = 5_000L),
        )
        assertTrue(timedOut.timedOut)
        assertEquals(124, timedOut.exitCode)
        assertEquals("HYSANDBOX_TIMEOUT", timedOut.stderr)
        assertEquals("cmd-42", cancelledId)
    }

    // --- HyShellBackend ---

    @Test
    fun shellBackendRejectsPathTraversalShellInterpretersAndArgvAbuse() = runTest {
        val libDir = tempDir.newFolder("nativeLibs")
        val backend = HyShellBackend(nativeLibraryDir = libDir)

        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_PATH_REJECTED),
            backend.validateRequest(HyExecRequest(command = "../evil")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_PATH_REJECTED),
            backend.validateRequest(HyExecRequest(command = "/bin/ls")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_SHELL_INTERPRETER_BLOCKED),
            backend.validateRequest(HyExecRequest(command = "sh", args = listOf("-c", "id"))),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_SHELL_INTERPRETER_BLOCKED),
            backend.validateRequest(HyExecRequest(command = "powershell.exe")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_COMMAND_REJECTED),
            backend.validateRequest(HyExecRequest(command = "ls;id")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_COMMAND_REJECTED),
            backend.validateRequest(HyExecRequest(command = "-v")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_ARG_REJECTED),
            backend.validateRequest(HyExecRequest(command = "rg", args = listOf("foo\u0000bar"))),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_WORKDIR_REJECTED),
            backend.validateRequest(HyExecRequest(command = "rg", workingDir = "/tmp/../etc")),
        )
        assertEquals(
            HyShellValidation.Rejected(HyShellBackend.REASON_ARGV_LIMIT_EXCEEDED),
            backend.validateRequest(
                HyExecRequest(command = "rg", args = List(HyShellBackend.MAX_ARGS + 1) { "a" }),
            ),
        )
        assertEquals(
            HyShellValidation.Valid,
            backend.validateRequest(HyExecRequest(command = "libhytool_rg.so", args = listOf("--json", "needle"))),
        )
    }

    @Test
    fun shellBackendResolvesOnlySafeBundledSoTools() {
        val libDir = tempDir.newFolder("nativeLibs2")
        val toolFile = File(libDir, "libhytool_echo.so").apply { writeText("bin") }
        File(libDir, "other.so").apply { writeText("bin") }

        val backend = HyShellBackend(nativeLibraryDir = libDir)
        assertEquals(listOf("libhytool_echo.so"), backend.listBundledSoTools())
        assertNotNull(backend.resolveSafeNativeLibraryBinary("libhytool_echo.so"))
        assertEquals(toolFile.canonicalFile, backend.resolveSafeNativeLibraryBinary("libhytool_echo.so"))
        assertNull(backend.resolveSafeNativeLibraryBinary("../libhytool_echo.so"))
        assertNull(backend.resolveSafeNativeLibraryBinary("libhytool_echo.so\u0000"))
        assertNull(backend.resolveSafeNativeLibraryBinary("libhytool_echo.txt"))
    }

    // --- HyExtBridgeBackend ---

    @Test
    fun extBridgeProbesExternalPackagesWithoutSourceCoupling() = runTest {
        val probe = PackageManagerHostProbe(
            isPackageInstalled = { it == HyExtBridgeBackend.PACKAGE_TERMUX },
            isPackageEnabled = { true },
            hasPermission = { false },
        )
        assertEquals(
            HyBackendStatus.NotInstalled,
            probe.probe(HyExternalHostKind.Appine),
        )
        val termuxStatus = probe.probe(HyExternalHostKind.Termux)
        assertTrue(termuxStatus is HyBackendStatus.PermissionDenied)

        val backend = HyExtBridgeBackend(hostProbe = probe)
        assertTrue(backend.probeStatus() is HyBackendStatus.PermissionDenied)
        val hosts = backend.probeHosts()
        assertEquals(HyBackendStatus.NotInstalled, hosts[HyExternalHostKind.Appine])
        assertTrue(hosts[HyExternalHostKind.Termux] is HyBackendStatus.PermissionDenied)

        val badReq = backend.execute(HyExecRequest(command = "ls", args = listOf("bad\u0000")))
        assertEquals(126, badReq.exitCode)
        assertEquals(HyExtBridgeBackend.REASON_INVALID_REQUEST, badReq.stderr)
    }

    @Test
    fun extBridgeRedactsRunnerExceptionsAndMapsUnboundInstalledHost() = runTest {
        val probe = PackageManagerHostProbe(
            isPackageInstalled = { it == HyExtBridgeBackend.PACKAGE_APPINE },
            isPackageEnabled = { true },
            hasPermission = { true },
        )
        val unboundBackend = HyExtBridgeBackend(hostProbe = probe)
        val unboundStatus = unboundBackend.probeStatus()
        assertTrue(unboundStatus is HyBackendStatus.Unavailable)
        assertEquals(
            HyExtBridgeBackend.REASON_RUNNER_UNBOUND,
            (unboundStatus as HyBackendStatus.Unavailable).reasonCode,
        )

        val throwingRunner = object : HyExternalRunner {
            override val hostKind: HyExternalHostKind = HyExternalHostKind.Termux
            override suspend fun probeStatus(): HyBackendStatus = HyBackendStatus.Available("1")
            override suspend fun execute(request: HyExecRequest): HyExecResult {
                error("secret token leaked in stack trace")
            }
            override fun cancelActive(commandId: String?) = Unit
        }
        val throwingBackend = HyExtBridgeBackend(runners = listOf(throwingRunner))
        val res = throwingBackend.execute(HyExecRequest(command = "echo"))
        assertEquals(126, res.exitCode)
        assertEquals(HyExtBridgeBackend.REASON_EXEC_ERROR, res.stderr)
        assertFalse(res.stderr.contains("secret"))
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
