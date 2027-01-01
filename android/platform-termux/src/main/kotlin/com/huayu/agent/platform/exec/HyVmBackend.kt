package com.huayu.agent.platform.exec

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Capability probe snapshot for Android native `AVF / pKVM` (`crosvm` + `HyRuntime`).
 */
data class HyVmCapability(
    val supported: Boolean,
    val systemPropertyValue: String,
    val hasVirtualizationFeature: Boolean,
)

/**
 * Injectable runner delegate targeting an optional `AVF / pKVM` microVM runtime.
 * Never embeds Ubuntu/proot/QEMU images.
 */
interface HyVmRunner {
    suspend fun execute(request: HyExecRequest): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * `HyVm` backend probing `ro.virtualization.supported` and Android's virtualization feature.
 */
class HyVmBackend(
    private val capabilityProvider: () -> HyVmCapability,
    private val vmRunner: HyVmRunner? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    constructor(
        context: Context,
        vmRunner: HyVmRunner? = null,
    ) : this(
        capabilityProvider = { probeAvfCapability(context.applicationContext) },
        vmRunner = vmRunner,
    )

    override val kind: HyExecBackendKind = HyExecBackendKind.HyVm

    fun probeCapability(): HyVmCapability = capabilityProvider()

    override suspend fun probeStatus(): HyBackendStatus {
        val capability = probeCapability()
        if (!capability.supported) {
            return HyBackendStatus.Unsupported("HYVM_AVF_NOT_SUPPORTED")
        }
        return if (vmRunner != null) {
            HyBackendStatus.Available(
                version = "hyvm-avf/1",
                detail = "ro.virtualization.supported=${capability.systemPropertyValue}",
            )
        } else {
            HyBackendStatus.Unavailable("HYVM_RUNTIME_NOT_ATTACHED")
        }
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        val capability = probeCapability()
        if (!capability.supported) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = "HYVM_AVF_NOT_SUPPORTED",
                truncated = false,
                timedOut = false,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
            )
        }
        val runner = vmRunner ?: return HyExecResult(
            backendUsed = kind,
            exitCode = 127,
            stdout = "",
            stderr = "HYVM_RUNTIME_NOT_ATTACHED",
            truncated = false,
            timedOut = false,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L),
        )
        return runner.execute(request)
    }

    override fun cancelActive(commandId: String?) {
        vmRunner?.cancelActive(commandId)
    }

    companion object {
        const val PROP_VIRTUALIZATION_SUPPORTED: String = "ro.virtualization.supported"
        private const val FEATURE_VIRTUALIZATION_FRAMEWORK: String =
            "android.software.virtualization_framework"

        fun probeAvfCapability(
            context: Context,
            propertyReader: (String) -> String = ::readSystemProperty,
        ): HyVmCapability {
            val propValue = runCatching { propertyReader(PROP_VIRTUALIZATION_SUPPORTED) }
                .getOrDefault("")
                .trim()
            val propSupported = propValue.equals("1", ignoreCase = true) ||
                propValue.equals("true", ignoreCase = true)
            val hasFeature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching {
                    context.packageManager.hasSystemFeature(FEATURE_VIRTUALIZATION_FRAMEWORK)
                }.getOrDefault(false)
            } else {
                false
            }
            return HyVmCapability(
                supported = propSupported || hasFeature,
                systemPropertyValue = propValue,
                hasVirtualizationFeature = hasFeature,
            )
        }

        private fun readSystemProperty(key: String): String = runCatching {
            val cls = Class.forName("android.os.SystemProperties")
            val method = cls.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, "") as? String).orEmpty()
        }.getOrDefault("")
    }
}
