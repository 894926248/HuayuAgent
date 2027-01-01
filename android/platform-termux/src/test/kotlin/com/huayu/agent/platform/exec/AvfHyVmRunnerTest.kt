package com.huayu.agent.platform.exec

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AvfHyVmRunnerTest {
    @get:Rule val folder = TemporaryFolder()
    private val installer by lazy { HyRuntimeInstaller(folder.root) }
    private val extractor by lazy { HyRuntimeArchiveExtractor(folder.root) }
    private val request = HyExecRequest("tool", commandId = "test-id")

    private fun runner(
        permission: Boolean = true,
        service: Boolean = true,
        bridge: AvfVmSessionBridge? = null,
    ) = AvfHyVmRunner(installer, extractor, { permission }, { service }, bridge)

    private fun ready() { extractor.extract(installer, installFixture(folder.root)) }

    private suspend fun expect(code: String, runner: AvfHyVmRunner) {
        val result = runner.execute(request)
        assertEquals(HyExecBackendKind.HyVm, result.backendUsed)
        assertEquals(126, result.exitCode)
        assertEquals(code, result.stderr)
        assertEquals("", result.stdout)
    }

    @Test fun missingImage() = runTest { expect("HYVM_IMAGE_NOT_INSTALLED", runner()) }

    @Test fun missingExtraction() = runTest {
        installFixture(folder.root)
        File(folder.root, "rootfs").mkdir()
        expect("HYVM_IMAGE_NOT_EXTRACTED", runner())
    }

    @Test fun permissionRequired() = runTest {
        ready()
        expect("HYVM_PERMISSION_REQUIRED", runner(permission = false))
    }

    @Test fun unavailableServiceOrBridge() = runTest {
        ready()
        expect("HYVM_AVF_UNAVAILABLE", runner(service = false))
        expect("HYVM_BRIDGE_UNAVAILABLE", runner())
    }

    @Test fun serviceLostBeforeSessionCreation() = runTest {
        ready()
        val bridge = AndroidAvfVmSessionBridge({ null }) { _, _ -> error("unexpected session") }
        expect("HYVM_AVF_UNAVAILABLE", runner(bridge = bridge))
    }

    @Test fun minirootfsAndIncompleteBootArtifactsCannotBoot() = runTest {
        ready()
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _ -> error("unexpected session") }
        expect("HYVM_KERNEL_MISSING", runner(bridge = bridge))
        val boot = folder.newFolder("boot")
        File(boot, "Image").writeText("kernel")
        File(boot, "initrd.img").createNewFile()
        assertEquals("HYVM_KERNEL_MISSING", bridge.execute(folder.root, request).stderr)
    }

    private fun guestRoot(): File {
        val boot = folder.newFolder("boot")
        File(boot, "vmlinuz").writeText("kernel")
        File(boot, "initrd.img").writeText("payload")
        return folder.root
    }

    @Test fun platformRejectionIsRedactedAndNeverRunsOnHost() = runTest {
        val root = guestRoot()
        val manager = Any()
        val bridge = AndroidAvfVmSessionBridge({ manager }) { service, guest ->
            assertSame(manager, service)
            assertEquals("vmlinuz", guest.kernel.name)
            assertEquals("initrd.img", guest.initrd.name)
            throw NoSuchMethodException("private")
        }
        val result = bridge.execute(root, request)
        assertEquals(126, result.exitCode)
        assertEquals("HYVM_BRIDGE_UNAVAILABLE", result.stderr)
        assertEquals("", result.stdout)
    }

    @Test fun creationWithoutGuestProtocolIsNotSuccess() = runTest {
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _ -> Unit }
        assertEquals("HYVM_BRIDGE_UNAVAILABLE", bridge.execute(guestRoot(), request).stderr)
    }

    @Test fun cancelIsSelectiveIdempotentAndDoesNotPoisonLaterSessions() = runTest {
        val root = guestRoot()
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _ -> awaitCancellation() }
        bridge.cancelActive(null)
        fun start(id: String?) = async(start = CoroutineStart.UNDISPATCHED) {
            bridge.execute(root, request.copy(commandId = id))
        }
        val first = start("same")
        val second = start("same")
        val other = start(null)
        repeat(2) { bridge.cancelActive("same") }
        assertEquals("HYVM_CANCELLED", first.await().stderr)
        assertEquals("HYVM_CANCELLED", second.await().stderr)
        assertTrue(other.isActive)
        val next = start("same")
        assertTrue(next.isActive)
        repeat(2) { bridge.cancelActive(null) }
        assertEquals("HYVM_CANCELLED", other.await().stderr)
        assertEquals("HYVM_CANCELLED", next.await().stderr)
        bridge.cancelActive(null)
    }

    @Test fun permissionRevokedAtBinding() = runTest {
        ready()
        val runner = AvfHyVmRunner(installer, extractor, { true }, { throw SecurityException("private") })
        expect("HYVM_PERMISSION_REQUIRED", runner)
    }

    @Test fun sessionReceivesRootRequestAndCancellation() = runTest {
        ready()
        var cancelled: String? = null
        lateinit var vm: AvfHyVmRunner
        val expected = HyExecResult(HyExecBackendKind.HyVm, 0, "guest", "", false, false, 1)
        vm = runner(bridge = object : AvfVmSessionBridge {
            override suspend fun execute(rootfs: File, request: HyExecRequest): HyExecResult {
                assertEquals(File(folder.root, "rootfs"), rootfs)
                assertSame(this@AvfHyVmRunnerTest.request, request)
                vm.cancelActive(request.commandId)
                return expected
            }
            override fun cancelActive(commandId: String?) { cancelled = commandId }
        })
        assertSame(expected, vm.execute(request))
        assertEquals(request.commandId, cancelled)
    }
}
