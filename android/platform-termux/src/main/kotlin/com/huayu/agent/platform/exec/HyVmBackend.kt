package com.huayu.agent.platform.exec

import android.content.Context

/**
 * Injectable runner delegate targeting an optional `AVF / pKVM / Gunyah` microVM runtime.
 * Never embeds Ubuntu/proot/QEMU images.
 */
interface HyVmRunner {
    suspend fun execute(request: HyExecRequest): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * `HyVm` backend probing `ro.virtualization.supported`, `/dev/kvm`, `/dev/gunyah`,
 * Android SDK level, virtualization system feature, and free storage via [HyVmCapabilityProbe].
 */
class HyVmBackend(
    private val capabilityProvider: () -> HyVmCapability,
    private val vmRunner: HyVmRunner? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    constructor(
        context: Context,
        vmRunner: HyVmRunner? = null,
        requiredStorageBytes: Long = HyVmCapabilityProbe.DEFAULT_REQUIRED_STORAGE_BYTES,
    ) : this(
        capabilityProvider = {
            HyVmCapabilityProbe.probeFromContext(
                context = context.applicationContext,
                requiredStorageBytes = requiredStorageBytes,
            )
        },
        vmRunner = vmRunner,
    )

    override val kind: HyExecBackendKind = HyExecBackendKind.HyVm

    fun probeCapability(): HyVmCapability = capabilityProvider()

    override suspend fun probeStatus(): HyBackendStatus {
        return when (val capability = probeCapability()) {
            is HyVmCapability.Unsupported ->
                HyBackendStatus.Unsupported(capability.reasonCode)

            is HyVmCapability.InsufficientStorage ->
                HyBackendStatus.Unavailable(HyVmCapabilityProbe.REASON_INSUFFICIENT_STORAGE)

            is HyVmCapability.ProbeUnknown ->
                HyBackendStatus.Unavailable(capability.reasonCode)

            is HyVmCapability.SupportedPkvm,
            is HyVmCapability.SupportedGunyah,
            is HyVmCapability.SupportedAvfUnknown,
            -> {
                if (vmRunner == null) {
                    HyBackendStatus.Unavailable("HYVM_RUNTIME_NOT_ATTACHED")
                } else {
                    val backendTag = when (capability) {
                        is HyVmCapability.SupportedPkvm -> "pkvm"
                        is HyVmCapability.SupportedGunyah -> "gunyah"
                        is HyVmCapability.SupportedAvfUnknown -> "avf-unknown"
                    }
                    HyBackendStatus.Available(
                        version = "hyvm-avf/1",
                        detail = "backend=$backendTag,sdk=${capability.sdkInt}," +
                            "prop=${capability.systemPropertyValue}," +
                            "avfFeature=${capability.hasAvfSystemFeature}," +
                            "freeBytes=${capability.availableStorageBytes}",
                    )
                }
            }
        }
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        if (containsNulByte(request)) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = "HYVM_INVALID_REQUEST",
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }

        when (val capability = probeCapability()) {
            is HyVmCapability.Unsupported -> {
                return HyExecResult(
                    backendUsed = kind,
                    exitCode = 126,
                    stdout = "",
                    stderr = capability.reasonCode,
                    truncated = false,
                    timedOut = false,
                    durationMs = elapsed(startMs),
                )
            }

            is HyVmCapability.InsufficientStorage -> {
                return HyExecResult(
                    backendUsed = kind,
                    exitCode = 126,
                    stdout = "",
                    stderr = HyVmCapabilityProbe.REASON_INSUFFICIENT_STORAGE,
                    truncated = false,
                    timedOut = false,
                    durationMs = elapsed(startMs),
                )
            }

            is HyVmCapability.ProbeUnknown -> {
                return HyExecResult(
                    backendUsed = kind,
                    exitCode = 126,
                    stdout = "",
                    stderr = capability.reasonCode,
                    truncated = false,
                    timedOut = false,
                    durationMs = elapsed(startMs),
                )
            }

            is HyVmCapability.SupportedPkvm,
            is HyVmCapability.SupportedGunyah,
            is HyVmCapability.SupportedAvfUnknown,
            -> Unit
        }

        val runner = vmRunner ?: return HyExecResult(
            backendUsed = kind,
            exitCode = 127,
            stdout = "",
            stderr = "HYVM_RUNTIME_NOT_ATTACHED",
            truncated = false,
            timedOut = false,
            durationMs = elapsed(startMs),
        )
        return runner.execute(request)
    }

    override fun cancelActive(commandId: String?) {
        vmRunner?.cancelActive(commandId)
    }

    private fun containsNulByte(request: HyExecRequest): Boolean {
        if (request.command.contains('\u0000')) return true
        if (request.workingDir?.contains('\u0000') == true) return true
        return request.args.any { it.contains('\u0000') }
    }

    private fun elapsed(startMs: Long): Long = (clockMs() - startMs).coerceAtLeast(0L)

    companion object {
        const val PROP_VIRTUALIZATION_SUPPORTED: String =
            HyVmCapabilityProbe.PROP_VIRTUALIZATION_SUPPORTED

        fun probeAvfCapability(
            context: Context,
            propertyReader: (String) -> String = HyVmCapabilityProbe::readSystemProperty,
            requiredStorageBytes: Long = HyVmCapabilityProbe.DEFAULT_REQUIRED_STORAGE_BYTES,
        ): HyVmCapability = HyVmCapabilityProbe.probeFromContext(
            context = context,
            requiredStorageBytes = requiredStorageBytes,
            propertyReader = propertyReader,
        )
    }
}
