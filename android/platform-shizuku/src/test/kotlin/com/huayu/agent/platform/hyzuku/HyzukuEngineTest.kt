package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.bridge.contracts.ExternalBridgeStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class HyzukuEngineTest {
    private val keyRef = CredentialRef("vault/hyzuku/wireless")

    @Test
    fun neitherModeActive_degradesGracefully_whileStatusSucceeds() = runTest {
        val audit = InMemoryPrivilegeAuditLog()
        val engine = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
            pairingClient = UnboundWirelessAdbPairingClient(),
            clockMs = { 10_000L },
            auditSink = audit,
        )

        val exec = engine.execute(PrivilegeExecRequest(command = "id"))
        assertNull(exec.modeUsed)
        assertEquals(127, exec.exitCode)
        assertEquals(HyzukuEngine.ERR_PRIVILEGE_UNAVAILABLE, exec.stderr)

        val status = engine.execute(PrivilegeExecRequest(command = HyzukuEngine.CMD_HYZUKU_STATUS))
        assertEquals(0, status.exitCode)
        assertTrue(status.stdout.contains(""""deviceOwner":false"""))
        assertTrue(status.stdout.contains(""""wirelessPaired":false"""))

        val bridgeStatus = engine.asExternalBridgePort().probeStatus()
        assertTrue(bridgeStatus is ExternalBridgeStatus.Unavailable)

        val records = audit.snapshot()
        assertEquals(2, records.size)
        assertEquals(PrivilegeAuditDecision.UNAVAILABLE, records[0].decision)
        assertEquals(PrivilegeAuditDecision.ALLOWED, records[1].decision)
    }

    @Test
    fun dualModeRouting_routesPolicyToDeviceOwnerAndShellToWireless() = runTest {
        val policy = FakeDevicePolicyGateway(isOwner = true)
        val wireless = FakePairedWirelessClient(keyRef)
        val audit = InMemoryPrivilegeAuditLog()
        val engine = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(policy),
            pairingClient = wireless,
            clockMs = { 12_000L },
            auditSink = audit,
        )

        val grantRes = engine.execute(
            PrivilegeExecRequest(
                command = HyzukuEngine.CMD_DPM_GRANT_PERMISSION,
                args = listOf("com.example.app", "android.permission.CAMERA"),
            ),
        )
        assertEquals(PrivilegeMode.DeviceOwner, grantRes.modeUsed)
        assertEquals(0, grantRes.exitCode)
        assertEquals(1, policy.permissionGrants.size)

        val suspendRes = engine.execute(
            PrivilegeExecRequest(
                command = HyzukuEngine.CMD_DPM_SET_SUSPENDED,
                args = listOf("com.example.app", "true"),
            ),
        )
        assertEquals(PrivilegeMode.DeviceOwner, suspendRes.modeUsed)
        assertEquals(0, suspendRes.exitCode)
        assertTrue(policy.suspendedPackages.contains("com.example.app"))

        val shellRes = engine.execute(
            PrivilegeExecRequest(
                command = "echo",
                args = listOf("ok"),
            ),
        )
        assertEquals(PrivilegeMode.WirelessAdb, shellRes.modeUsed)
        assertEquals(0, shellRes.exitCode)
        assertEquals("shell:echo ok", shellRes.stdout)

        assertTrue(audit.snapshot().all { it.decision == PrivilegeAuditDecision.ALLOWED })
    }

    @Test
    fun capabilityMismatch_doesNotRouteAcrossIncompatibleModes() = runTest {
        val ownerOnly = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = true)),
            pairingClient = UnboundWirelessAdbPairingClient(),
        )
        val shellAttempt = ownerOnly.execute(PrivilegeExecRequest(command = "ls", args = listOf("/sdcard")))
        assertNull(shellAttempt.modeUsed)
        assertEquals(127, shellAttempt.exitCode)
        assertTrue(shellAttempt.stderr.contains("WirelessAdb"))

        val wirelessOnly = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
            pairingClient = FakePairedWirelessClient(keyRef),
        )
        val dpmAttempt = wirelessOnly.execute(
            PrivilegeExecRequest(
                command = HyzukuEngine.CMD_DPM_GRANT_PERMISSION,
                args = listOf("com.example.app", "android.permission.CAMERA"),
            ),
        )
        assertNull(dpmAttempt.modeUsed)
        assertEquals(127, dpmAttempt.exitCode)
        assertTrue(dpmAttempt.stderr.contains("DeviceOwner"))
    }

    @Test
    fun revokedGrantAndProtectedPath_hardBlockEvenWithFullAccess() = runTest {
        val grantStore = InMemoryHyzukuGrantStore()
        grantStore.save(
            HyzukuGrantRecord(
                projectId = "proj-revoked",
                granted = false,
                updatedAtMs = 1L,
            ),
        )
        grantStore.save(
            HyzukuGrantRecord(
                projectId = "proj-full",
                granted = true,
                fullAccessGranted = true,
                updatedAtMs = 2L,
            ),
        )
        val audit = InMemoryPrivilegeAuditLog()
        val engine = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
            pairingClient = FakePairedWirelessClient(keyRef),
            grantStore = grantStore,
            clockMs = { 20_000L },
            auditSink = audit,
        )

        val revoked = engine.execute(
            PrivilegeExecRequest(command = "echo", args = listOf("hi"), projectId = "proj-revoked"),
        )
        assertEquals(126, revoked.exitCode)
        assertEquals(HyzukuEngine.ERR_GRANT_REVOKED, revoked.stderr)

        val protectedHit = engine.execute(
            PrivilegeExecRequest(
                command = "cat",
                args = listOf("/data/data/com.huayu.agent/files/redb/huayu_main.redb"),
                projectId = "proj-full",
            ),
        )
        assertEquals(126, protectedHit.exitCode)
        assertTrue(protectedHit.stderr.startsWith(HyzukuEngine.ERR_PROTECTED_PATH_DENIED))

        // Verify audit never leaks command arguments or sensitive path details.
        val lastAudit = audit.snapshot().last()
        assertEquals(PrivilegeAuditDecision.DENIED_PROTECTED_PATH, lastAudit.decision)
        assertEquals("project:proj-full", lastAudit.scope)
        assertFalse(lastAudit.toString().contains("huayu_main.redb"))
    }

    @Test
    fun execute_blocksCompoundProtectedCommandEvenWithFullAccess() = runTest {
        val tempRoot = Files.createTempDirectory("hyzuku-engine-compound-")
        try {
            val appDir = Files.createDirectories(tempRoot.resolve("app"))
            val appDatabases = Files.createDirectories(appDir.resolve("databases"))
            val dbFile = Files.write(appDatabases.resolve("store"), "db".toByteArray(Charsets.UTF_8))

            val grantStore = InMemoryHyzukuGrantStore()
            grantStore.save(
                HyzukuGrantRecord(
                    projectId = "proj-full",
                    granted = true,
                    fullAccessGranted = true,
                    updatedAtMs = 1L,
                ),
            )
            val audit = InMemoryPrivilegeAuditLog()
            val engine = HyzukuEngine(
                deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
                pairingClient = FakePairedWirelessClient(keyRef),
                grantStore = grantStore,
                clockMs = { 21_000L },
                auditSink = audit,
                appDataDir = appDir.toString(),
            )

            val res = engine.execute(
                PrivilegeExecRequest(
                    command = "cat '$dbFile'",
                    projectId = "proj-full",
                ),
            )
            assertEquals(126, res.exitCode)
            assertEquals(
                "${HyzukuEngine.ERR_PROTECTED_PATH_DENIED}:${HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED}",
                res.stderr,
            )
            assertEquals(PrivilegeAuditDecision.DENIED_PROTECTED_PATH, audit.snapshot().last().decision)
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun execute_blocksSymlinkToProtectedPathAndDanglingSymlinkFailClosed() = runTest {
        val tempRoot = Files.createTempDirectory("hyzuku-engine-symlink-")
        try {
            val probeTarget = Files.write(tempRoot.resolve("probe.txt"), "ok".toByteArray(Charsets.UTF_8))
            val probeLink = tempRoot.resolve("probe_link.txt")
            val canSymlink = try {
                Files.createSymbolicLink(probeLink, probeTarget)
                true
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IOException) {
                false
            }
            assumeTrue("OS/user lacks symlink creation privilege; skipping symlink engine test", canSymlink)

            val appDir = Files.createDirectories(tempRoot.resolve("app"))
            val appRedb = Files.createDirectories(appDir.resolve("files/redb"))
            val redbFile = Files.write(appRedb.resolve("huayu_main.redb"), "redb".toByteArray(Charsets.UTF_8))
            val ws = Files.createDirectories(tempRoot.resolve("ws"))

            val benignLink = ws.resolve("export.txt")
            Files.createSymbolicLink(benignLink, redbFile)

            val danglingLink = ws.resolve("broken.txt")
            Files.createSymbolicLink(danglingLink, ws.resolve("nonexistent.txt"))

            val grantStore = InMemoryHyzukuGrantStore()
            grantStore.save(
                HyzukuGrantRecord(
                    projectId = "proj-full",
                    granted = true,
                    fullAccessGranted = true,
                    updatedAtMs = 1L,
                ),
            )
            val audit = InMemoryPrivilegeAuditLog()
            val engine = HyzukuEngine(
                deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
                pairingClient = FakePairedWirelessClient(keyRef),
                grantStore = grantStore,
                clockMs = { 22_000L },
                auditSink = audit,
                appDataDir = appDir.toString(),
            )

            val symlinkHit = engine.execute(
                PrivilegeExecRequest(
                    command = "cat",
                    args = listOf(benignLink.toString()),
                    projectId = "proj-full",
                ),
            )
            assertEquals(126, symlinkHit.exitCode)
            assertEquals(
                "${HyzukuEngine.ERR_PROTECTED_PATH_DENIED}:${HyzukuProtectedPaths.REASON_REDB_PROTECTED}",
                symlinkHit.stderr,
            )
            assertFalse(audit.snapshot().last().toString().contains("huayu_main.redb"))

            val danglingHit = engine.execute(
                PrivilegeExecRequest(
                    command = "cat",
                    args = listOf(danglingLink.toString()),
                    projectId = "proj-full",
                ),
            )
            assertEquals(126, danglingHit.exitCode)
            assertEquals(
                "${HyzukuEngine.ERR_PROTECTED_PATH_DENIED}:${HyzukuProtectedPaths.REASON_SYMLINK_UNRESOLVED}",
                danglingHit.stderr,
            )
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun pairWireless_clearsCodeAndAuditsWithoutSecrets() = runTest {
        val grantStore = InMemoryHyzukuGrantStore()
        val audit = InMemoryPrivilegeAuditLog()
        val engine = HyzukuEngine(
            deviceOwnerController = HyDeviceOwnerController(FakeDevicePolicyGateway(isOwner = false)),
            pairingClient = FakePairedWirelessClient(keyRef),
            grantStore = grantStore,
            clockMs = { 30_000L },
            auditSink = audit,
        )

        val badCode = "abcdef".toCharArray()
        val badState = engine.pairWireless(
            WirelessPairingRequest(WirelessPairingTarget("127.0.0.1", 37123), badCode, keyRef),
            projectId = "proj-1",
        )
        assertTrue(badState is WirelessPairingState.Failed)
        assertTrue(badCode.all { it == '\u0000' })
        assertEquals(PrivilegeAuditDecision.DENIED_INVALID_INPUT, audit.snapshot().last().decision)
        assertFalse(audit.snapshot().last().toString().contains("abcdef"))

        val goodCode = "654321".toCharArray()
        val okState = engine.pairWireless(
            WirelessPairingRequest(WirelessPairingTarget("127.0.0.1", 37123), goodCode, keyRef),
            projectId = "proj-1",
        )
        assertTrue(okState is WirelessPairingState.Paired)
        assertTrue(goodCode.all { it == '\u0000' })
        assertTrue(grantStore.resolveEffective("proj-1")!!.granted)
        assertEquals(PrivilegeAuditDecision.ALLOWED, audit.snapshot().last().decision)
        assertFalse(audit.snapshot().last().toString().contains("654321"))
    }

    private class FakeDevicePolicyGateway(
        private val isOwner: Boolean,
    ) : DevicePolicyGateway {
        val permissionGrants = mutableListOf<Triple<String, String, Boolean>>()
        val suspendedPackages = mutableSetOf<String>()

        override fun queryStatus(): DeviceOwnerStatus = DeviceOwnerStatus(
            isAdminActive = isOwner,
            isDeviceOwner = isOwner,
            isProfileOwner = false,
        )

        override fun setPermissionGrantState(
            targetPackage: String,
            permission: String,
            granted: Boolean,
        ): Boolean {
            if (!isOwner) return false
            permissionGrants.add(Triple(targetPackage, permission, granted))
            return true
        }

        override fun isPackageSuspended(targetPackage: String): Boolean =
            isOwner && targetPackage in suspendedPackages

        override fun setPackageSuspended(targetPackage: String, suspended: Boolean): Boolean {
            if (!isOwner) return false
            if (suspended) suspendedPackages.add(targetPackage) else suspendedPackages.remove(targetPackage)
            return true
        }
    }

    private class FakePairedWirelessClient(
        private val keyRef: CredentialRef,
    ) : WirelessAdbPairingClient {
        private var state: WirelessPairingState = WirelessPairingState.Paired(
            keyRef = keyRef,
            pairedAtMs = 1_000L,
            transportVersion = "hyzuku-wireless-adb/1",
        )

        override fun currentState(): WirelessPairingState = state

        override suspend fun discoverTarget(timeoutMs: Long): WirelessPairingTarget? = null

        override suspend fun pair(request: WirelessPairingRequest): WirelessPairingState {
            request.clearPairingCode()
            state = WirelessPairingState.Paired(keyRef = request.keyRef, pairedAtMs = 2_000L)
            return state
        }

        override suspend fun connect(keyRef: CredentialRef, host: String, port: Int): WirelessPairingState = state

        override suspend fun executeShell(
            command: String,
            args: List<String>,
            timeoutMs: Long,
            maxOutputBytes: Int,
        ): WirelessShellOutcome = WirelessShellOutcome(
            exitCode = 0,
            stdout = "shell:$command ${args.joinToString(" ")}",
            stderr = "",
            truncated = false,
            timedOut = false,
            durationMs = 5L,
        )

        override fun cancelActive(commandId: String?) = Unit

        override fun disconnect() {
            state = WirelessPairingState.Idle
        }
    }

    private class InMemoryHyzukuGrantStore : HyzukuGrantStore {
        private var global: HyzukuGrantRecord? = null
        private val projects = mutableMapOf<String, HyzukuGrantRecord>()

        override suspend fun loadGlobal(): HyzukuGrantRecord? = global

        override suspend fun loadProjectOverride(projectId: String): HyzukuGrantRecord? = projects[projectId]

        override suspend fun save(record: HyzukuGrantRecord): Boolean {
            if (record.projectId == null) global = record else projects[record.projectId] = record
            return true
        }

        override suspend fun clear(projectId: String?): Boolean {
            if (projectId == null) global = null else projects.remove(projectId)
            return true
        }
    }
}
