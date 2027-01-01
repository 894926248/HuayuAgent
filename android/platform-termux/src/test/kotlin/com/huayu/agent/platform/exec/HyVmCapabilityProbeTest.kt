package com.huayu.agent.platform.exec

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyVmCapabilityProbeTest {

    private val twoGib = 2L * 1024L * 1024L * 1024L
    private val oneGib = 1L * 1024L * 1024L * 1024L

    @Test
    fun classifiesPkvmWhenKvmDevicePresent() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "1" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_KVM_PATH },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.SupportedPkvm)
        assertTrue(result.supported)
        assertTrue(result.hasKvmDevice)
        assertFalse(result.hasGunyahDevice)
        assertEquals(35, result.sdkInt)
    }

    @Test
    fun classifiesGunyahWhenOnlyGunyahDevicePresent() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "true" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_GUNYAH_PATH },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.SupportedGunyah)
        assertTrue(result.supported)
        assertTrue(result.hasGunyahDevice)
        assertFalse(result.hasKvmDevice)
    }

    @Test
    fun classifiesAvfUnknownWhenFeatureSupportedWithoutKnownDevNode() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 34,
            propertyReader = { "1" },
            hasVirtualizationFeature = { false },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.SupportedAvfUnknown)
        assertTrue(result.supported)
    }

    @Test
    fun classifiesUnsupportedWhenNoVirtualizationSignal() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "0" },
            hasVirtualizationFeature = { false },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.Unsupported)
        assertFalse(result.supported)
        assertEquals(
            HyVmCapabilityProbe.REASON_NOT_SUPPORTED,
            (result as HyVmCapability.Unsupported).reasonCode,
        )
    }

    @Test
    fun classifiesUnsupportedWhenSdkBelowAndroid14EvenWithDevKvm() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 33,
            propertyReader = { "1" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_KVM_PATH },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.Unsupported)
        assertFalse(result.supported)
        assertEquals(
            HyVmCapabilityProbe.REASON_SDK_TOO_OLD,
            (result as HyVmCapability.Unsupported).reasonCode,
        )
    }

    @Test
    fun classifiesInsufficientStorageWithGunyahHint() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "1" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_GUNYAH_PATH },
            availableStorageBytesProvider = { 512L * 1024L * 1024L },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.InsufficientStorage)
        assertFalse(result.supported)
        assertEquals(
            HyVmHypervisorKind.Gunyah,
            (result as HyVmCapability.InsufficientStorage).hypervisorHint,
        )
    }

    @Test
    fun classifiesProbeUnknownWhenStatFsThrows() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "1" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_KVM_PATH },
            availableStorageBytesProvider = { error("statfs failed") },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.ProbeUnknown)
        assertFalse(result.supported)
        assertEquals(-1L, result.availableStorageBytes)
        val unknown = result as HyVmCapability.ProbeUnknown
        assertEquals(HyVmCapabilityProbe.REASON_PROBE_ERROR, unknown.reasonCode)
        assertTrue(
            unknown.probeErrors.any {
                it.source == HyVmCapabilityProbe.SOURCE_STORAGE && it.detail.contains("statfs failed")
            },
        )
    }

    @Test
    fun classifiesProbeUnknownWhenStorageReturnsNegativeBytes() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "1" },
            hasVirtualizationFeature = { true },
            deviceExists = { it == HyVmCapabilityProbe.DEV_KVM_PATH },
            availableStorageBytesProvider = { -1L },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.ProbeUnknown)
        assertFalse(result.supported)
        val unknown = result as HyVmCapability.ProbeUnknown
        assertEquals(HyVmCapabilityProbe.REASON_PROBE_ERROR, unknown.reasonCode)
        assertTrue(unknown.probeErrors.any { it.source == HyVmCapabilityProbe.SOURCE_STORAGE })
    }

    @Test
    fun classifiesProbeUnknownWhenSignalProbesThrow() {
        val propResult = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { throw SecurityException("prop denied") },
            hasVirtualizationFeature = { false },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(propResult is HyVmCapability.ProbeUnknown)
        assertTrue(
            (propResult as HyVmCapability.ProbeUnknown).probeErrors.any {
                it.source == HyVmCapabilityProbe.SOURCE_SYSTEM_PROPERTY && it.detail.contains("prop denied")
            },
        )

        val featureResult = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "0" },
            hasVirtualizationFeature = { error("pm unavailable") },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(featureResult is HyVmCapability.ProbeUnknown)
        assertTrue(
            (featureResult as HyVmCapability.ProbeUnknown).probeErrors.any {
                it.source == HyVmCapabilityProbe.SOURCE_VIRTUALIZATION_FEATURE
            },
        )

        val pkgResult = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "0" },
            hasVirtualizationFeature = { false },
            hasVirtualizationTerminalPackage = { throw SecurityException("pkg query blocked") },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(pkgResult is HyVmCapability.ProbeUnknown)
        assertTrue(
            (pkgResult as HyVmCapability.ProbeUnknown).probeErrors.any {
                it.source == HyVmCapabilityProbe.SOURCE_TERMINAL_PACKAGE
            },
        )

        val devResult = HyVmCapabilityProbe.probe(
            sdkInt = 35,
            propertyReader = { "0" },
            hasVirtualizationFeature = { false },
            deviceExists = { throw SecurityException("selinux denied $it") },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(devResult is HyVmCapability.ProbeUnknown)
        val devErrors = (devResult as HyVmCapability.ProbeUnknown).probeErrors
        assertTrue(devErrors.any { it.source == HyVmCapabilityProbe.SOURCE_DEVICE_KVM })
        assertTrue(devErrors.any { it.source == HyVmCapabilityProbe.SOURCE_DEVICE_GUNYAH })
    }

    @Test
    fun keepsSupportedWhenPositiveSignalAndStorageValidDespitePropertyError() {
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 36,
            propertyReader = { throw SecurityException("hidden api blocked") },
            hasVirtualizationFeature = { false },
            hasAvfSystemFeature = { true },
            deviceExists = { false },
            availableStorageBytesProvider = { twoGib },
            requiredStorageBytes = oneGib,
        )
        assertTrue(result is HyVmCapability.SupportedAvfUnknown)
        assertTrue(result.supported)
    }

    @Test
    fun vmBackendReportsProbeErrorUnavailableForProbeUnknown() = runTest {
        val fakeRunner = object : HyVmRunner {
            override suspend fun execute(request: HyExecRequest): HyExecResult = error("should not run")
            override fun cancelActive(commandId: String?) = Unit
        }
        val backend = HyVmBackend(
            capabilityProvider = {
                HyVmCapabilityProbe.probe(
                    sdkInt = 35,
                    propertyReader = { "1" },
                    hasVirtualizationFeature = { true },
                    deviceExists = { it == HyVmCapabilityProbe.DEV_KVM_PATH },
                    availableStorageBytesProvider = { error("statfs failed") },
                    requiredStorageBytes = oneGib,
                )
            },
            vmRunner = fakeRunner,
        )
        val status = backend.probeStatus()
        assertTrue(status is HyBackendStatus.Unavailable)
        assertEquals(
            HyVmCapabilityProbe.REASON_PROBE_ERROR,
            (status as HyBackendStatus.Unavailable).reasonCode,
        )
        val exec = backend.execute(HyExecRequest(command = "uname"))
        assertEquals(126, exec.exitCode)
        assertEquals(HyVmCapabilityProbe.REASON_PROBE_ERROR, exec.stderr)
    }

    @Test
    fun vmBackendReportsGunyahAndBlocksInsufficientStorageAndNulBytes() = runTest {
        val fakeRunner = object : HyVmRunner {
            override suspend fun execute(request: HyExecRequest): HyExecResult = HyExecResult(
                backendUsed = HyExecBackendKind.HyVm,
                exitCode = 0,
                stdout = "ok",
                stderr = "",
                truncated = false,
                timedOut = false,
                durationMs = 1L,
            )

            override fun cancelActive(commandId: String?) = Unit
        }

        val gunyahBackend = HyVmBackend(
            capabilityProvider = {
                HyVmCapabilityProbe.classify(
                    HyVmProbeSnapshot(
                        sdkInt = 35,
                        systemPropertyValue = "1",
                        hasVirtualizationFeature = true,
                        hasKvmDevice = false,
                        hasGunyahDevice = true,
                        availableStorageBytes = twoGib,
                    ),
                    requiredStorageBytes = oneGib,
                )
            },
            vmRunner = fakeRunner,
        )
        val status = gunyahBackend.probeStatus()
        assertTrue(status is HyBackendStatus.Available)
        assertTrue((status as HyBackendStatus.Available).detail!!.contains("backend=gunyah"))
        assertEquals(0, gunyahBackend.execute(HyExecRequest(command = "uname")).exitCode)
        assertEquals(
            "HYVM_INVALID_REQUEST",
            gunyahBackend.execute(HyExecRequest(command = "uname", args = listOf("bad\u0000arg"))).stderr,
        )

        val lowStorageBackend = HyVmBackend(
            capabilityProvider = {
                HyVmCapabilityProbe.classify(
                    HyVmProbeSnapshot(
                        sdkInt = 35,
                        systemPropertyValue = "1",
                        hasVirtualizationFeature = true,
                        hasKvmDevice = true,
                        hasGunyahDevice = false,
                        availableStorageBytes = 100L,
                    ),
                    requiredStorageBytes = oneGib,
                )
            },
            vmRunner = fakeRunner,
        )
        val lowStatus = lowStorageBackend.probeStatus()
        assertTrue(lowStatus is HyBackendStatus.Unavailable)
        assertEquals(
            HyVmCapabilityProbe.REASON_INSUFFICIENT_STORAGE,
            (lowStatus as HyBackendStatus.Unavailable).reasonCode,
        )
        assertEquals(
            HyVmCapabilityProbe.REASON_INSUFFICIENT_STORAGE,
            lowStorageBackend.execute(HyExecRequest(command = "uname")).stderr,
        )
    }

    @Test
    fun classifiesVivoAndroid17AsSupportedViaAvfSystemFeature() {
        val fiftyOneGib = 51L * 1024L * 1024L * 1024L
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 37,
            propertyReader = { "" },
            hasVirtualizationFeature = { false },
            hasAvfSystemFeature = { true },
            deviceExists = { false },
            availableStorageBytesProvider = { fiftyOneGib },
        )
        assertTrue(result is HyVmCapability.SupportedAvfUnknown)
        assertTrue(result.supported)
        assertTrue(result.hasAvfSystemFeature)
        assertTrue(result.hasVirtualizationFeature)
        assertFalse(result.hasKvmDevice)
        assertFalse(result.hasGunyahDevice)
        assertEquals(37, result.sdkInt)
        assertEquals("", result.systemPropertyValue)
        assertEquals(fiftyOneGib, result.availableStorageBytes)
    }

    @Test
    fun classifiesSupportedViaVirtualizationTerminalPackageFallback() {
        val fiftyOneGib = 51L * 1024L * 1024L * 1024L
        val result = HyVmCapabilityProbe.probe(
            sdkInt = 37,
            propertyReader = { "" },
            hasVirtualizationFeature = { false },
            hasAvfSystemFeature = { false },
            hasVirtualizationTerminalPackage = { true },
            deviceExists = { false },
            availableStorageBytesProvider = { fiftyOneGib },
        )
        assertTrue(result is HyVmCapability.SupportedAvfUnknown)
        assertTrue(result.supported)
        assertFalse(result.hasAvfSystemFeature)
        assertFalse(result.hasKvmDevice)
        assertFalse(result.hasGunyahDevice)
    }
}
