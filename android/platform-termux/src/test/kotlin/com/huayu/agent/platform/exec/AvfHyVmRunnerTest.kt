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
        val bridge = AndroidAvfVmSessionBridge({ null }) { _, _, _ -> error("unexpected session") }
        expect("HYVM_AVF_UNAVAILABLE", runner(bridge = bridge))
    }

    @Test fun rootfsDoesNotRequireKernelArtifacts() = runTest {
        ready()
        val expected = HyExecResult(HyExecBackendKind.HyVm, 7, "guest", "", false, false, 0)
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, root, req -> assertSame(folder.root, root); assertSame(request, req); expected }
        assertEquals(expected, bridge.execute(folder.root, request).copy(durationMs = 0))
    }

    private fun guestRoot(): File = folder.root


    @Test fun platformRejectionIsRedactedAndNeverRunsOnHost() = runTest {
        val root = guestRoot()
        val manager = Any()
        val bridge = AndroidAvfVmSessionBridge({ manager }) { service, _, req ->
            assertSame(manager, service)
            assertSame(request, req)
            throw NoSuchMethodException("private")
        }
        val result = bridge.execute(root, request)
        assertEquals(126, result.exitCode)
        assertEquals("HYVM_BRIDGE_UNAVAILABLE", result.stderr)
        assertEquals("", result.stdout)
    }

    @Test fun creationWithoutGuestProtocolIsNotSuccess() = runTest {
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _, _ -> throw java.io.EOFException() }
        assertEquals("HYVM_BRIDGE_UNAVAILABLE", bridge.execute(guestRoot(), request).stderr)
    }

    @Test fun cancelIsSelectiveIdempotentAndDoesNotPoisonLaterSessions() = runTest {
        val root = guestRoot()
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _, _ -> awaitCancellation() }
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

    class VmRegistry {
        val deleted = mutableListOf<String>()
        fun delete(name: String) { deleted += name }
    }

    @Test fun onlyChangedPayloadIsDeletedAndRecreatedOnce() = runTest {
        val manager = VmRegistry()
        var starts = 0
        val result = AndroidAvfVmSessionBridge.withPayloadRecovery(manager) {
            if (++starts == 1) throw AndroidAvfVmSessionBridge.callbackFailure(2)
            "ready"
        }
        assertEquals("ready", result)
        assertEquals(listOf("huayu_hyvm"), manager.deleted)
        for (code in listOf(1, 2, 3)) {
            manager.deleted.clear()
            starts = 0
            val error = runCatching {
                AndroidAvfVmSessionBridge.withPayloadRecovery(manager) {
                    starts++
                    throw AndroidAvfVmSessionBridge.callbackFailure(code)
                }
            }.exceptionOrNull()
            assertTrue(error is AndroidAvfVmSessionBridge.StartFailure)
            assertEquals(if (code == 2) 2 else 1, starts)
            assertEquals(starts - 1, manager.deleted.size)
        }
    }

    @Test fun pingRetriesOnlyRefusedConnectionsWithinBudget() = runTest {
        fun failed(message: String) = java.lang.reflect.InvocationTargetException(Exception(java.io.IOException(message)))
        var attempts = 0
        val success = AndroidAvfVmSessionBridge.initialPing {
            if (++attempts < 3) throw failed("ECONNREFUSED")
            true
        }
        assertTrue(success)
        assertEquals(3, attempts)
        for ((reason, count) in listOf("Connection refused" to 5, "Denied" to 1)) {
            attempts = 0
            val error = runCatching {
                AndroidAvfVmSessionBridge.initialPing { attempts++; throw failed(reason) }
            }.exceptionOrNull()
            assertTrue(error is java.lang.reflect.InvocationTargetException)
            assertEquals(count, attempts)
        }
    }

    @Test fun guestFailuresAreNotTransportFailures() {
        for (error in listOf("COMMAND_NOT_FOUND", "EXEC_FAILED", "DUPLICATE_ID")) {
            val code = if (error == "COMMAND_NOT_FOUND") 127 else 126
            val result = AndroidAvfVmSessionBridge.guestResult(code, "partial", "detail", error, false, false, false, 128)
            assertEquals(code, result.exitCode)
            assertEquals("partial", result.stdout)
            assertEquals("$error: detail", result.stderr)
        }
    }

    @Test fun archiveChunksAreBoundedAndFinalizedExactlyOnce() = runTest {
        val archive = folder.newFile()
        val chunk = 256 shl 10
        for (size in listOf(chunk, chunk + 1)) {
            val bytes = ByteArray(size) { it.toByte() }
            archive.writeBytes(bytes)
            val received = java.io.ByteArrayOutputStream()
            var finishes = 0
            assertNull(AndroidAvfVmSessionBridge.streamArchive(archive, archive.length()) { offset, data, finish ->
                assertEquals(received.size().toLong(), offset)
                val decoded = java.util.Base64.getDecoder().decode(data)
                assertTrue(decoded.size in 1..chunk)
                received.write(decoded)
                if (finish) { finishes++; assertEquals(size, received.size()) }
                null
            })
            assertEquals(1, finishes)
            assertArrayEquals(bytes, received.toByteArray())
        }
    }

    @Test fun failedStartIsDistinct() = runTest {
        val bridge = AndroidAvfVmSessionBridge({ Any() }) { _, _, _ -> throw AndroidAvfVmSessionBridge.StartFailure() }
        assertEquals("HYVM_VM_START_FAILED", bridge.execute(folder.root, request).stderr)
    }

    @Test fun framesUseBigEndianByteLengthAndRejectInvalidData() {
        val bytes = java.io.ByteArrayOutputStream()
        val body = "花雨".toByteArray()
        AndroidAvfVmSessionBridge.writeFrame(java.io.DataOutputStream(bytes), body)
        assertArrayEquals(byteArrayOf(0, 0, 0, 6) + body, bytes.toByteArray())
        fun decode(frame: ByteArray) = AndroidAvfVmSessionBridge.readFrame(java.io.DataInputStream(frame.inputStream()))
        assertEquals("花雨", decode(bytes.toByteArray()))
        for (frame in listOf(ByteArray(4), byteArrayOf(0, 16, 0, 1), byteArrayOf(0, 0, 0, 2, 1), byteArrayOf(0, 0, 0, 1, -1))) {
            assertThrows(java.io.IOException::class.java) { decode(frame) }
        }
        assertThrows(java.io.IOException::class.java) {
            AndroidAvfVmSessionBridge.writeFrame(java.io.DataOutputStream(bytes), ByteArray(1_048_577))
        }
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
