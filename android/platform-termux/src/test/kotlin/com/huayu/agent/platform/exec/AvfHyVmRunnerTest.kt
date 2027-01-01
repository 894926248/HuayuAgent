package com.huayu.agent.platform.exec

import java.io.File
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
        expect("HYVM_AVF_UNAVAILABLE", runner())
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
