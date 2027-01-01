package com.huayu.agent

import android.app.Application
import android.os.PowerManager
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.runtime.AndroidHostBridge
import com.huayu.agent.bridge.runtime.KeystoreSecretStore
import com.huayu.agent.bridge.runtime.NativeCoreRpcClient
import com.huayu.agent.debugapi.DebugApiHost
import com.huayu.agent.platform.keepalive.AlarmSchedulerAdapter
import com.huayu.agent.platform.keepalive.AndroidWakeLockBackend
import com.huayu.agent.platform.keepalive.RefCountWakeLock
import org.json.JSONObject
import com.huayu.agent.platform.browser.HyWebViewEngine
import com.huayu.agent.platform.exec.HyExecRouter
import com.huayu.agent.platform.exec.HyExtBridgeBackend
import com.huayu.agent.platform.exec.HySandboxBackend
import com.huayu.agent.platform.exec.HyShellBackend
import com.huayu.agent.platform.exec.HyVmBackend
import com.huayu.agent.platform.hyzuku.HyzukuEngine
import com.huayu.agent.platform.keepalive.VivoKeepAliveGuide

/**
 * HuayuAgent root Application container.
 * Holds platform adapters strictly behind `core-bridge/contracts` with zero `.so` coupling.
 */
class HuayuAgentApplication : Application(), DebugApiHost {
    lateinit var hyzukuEngine: HyzukuEngine
        private set

    lateinit var vivoKeepAliveGuide: VivoKeepAliveGuide
        private set

    lateinit var execRouter: HyExecRouter
        private set

    lateinit var browserEngine: HyWebViewEngine
        private set

    private val host by lazy {
        AndroidHostBridge(
            KeystoreSecretStore(this), AlarmSchedulerAdapter(this),
            RefCountWakeLock(AndroidWakeLockBackend(requireNotNull(getSystemService(PowerManager::class.java)))),
        )
    }
    private val runtime by lazy { NativeCoreRpcClient(this, host) }
    val rpcClient: CoreRpcClient get() = runtime
    override val coreRpcClient: CoreRpcClient get() = runtime
    override fun planeFor(method: String) = runtime.planeFor(method)
    override val activeWakeLocks: Int get() = host.wakeLockPort.activeHoldCount()
    override fun hostCapabilities(): JSONObject = JSONObject()
        .put("exactAlarms", host.alarmScheduler.canScheduleExactAlarms())
        .put("externalBridges", org.json.JSONArray(host.externalBridges.keys.map { it.name }))

    override fun onCreate() {
        super.onCreate()
        hyzukuEngine = HyzukuEngine(this)
        vivoKeepAliveGuide = VivoKeepAliveGuide(this)
        execRouter = HyExecRouter(
            backends = listOf(
                HyShellBackend(this),
                HySandboxBackend(),
                HyVmBackend(this),
                HyExtBridgeBackend(),
            ),
        )
        browserEngine = HyWebViewEngine(this)
    }
}
