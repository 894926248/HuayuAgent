package com.huayu.agent

import android.app.Application
import com.huayu.agent.bridge.contracts.CoreRpcClient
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
class HuayuAgentApplication : Application() {
    lateinit var hyzukuEngine: HyzukuEngine
        private set

    lateinit var vivoKeepAliveGuide: VivoKeepAliveGuide
        private set

    lateinit var execRouter: HyExecRouter
        private set

    lateinit var browserEngine: HyWebViewEngine
        private set

    /** Populated by W3-B runtime wiring when `libhuayu_agent_core.so` is attached. */
    var rpcClient: CoreRpcClient? = null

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
