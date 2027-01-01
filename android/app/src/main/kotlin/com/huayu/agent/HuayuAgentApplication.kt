package com.huayu.agent

import android.app.Application
import android.net.nsd.NsdManager
import android.os.PowerManager
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.runtime.AndroidHostBridge
import com.huayu.agent.bridge.runtime.KeystoreSecretStore
import com.huayu.agent.bridge.runtime.NativeCoreRpcClient
import com.huayu.agent.debugapi.DebugApiHost
import com.huayu.agent.platform.browser.HyBrowserSessionController
import com.huayu.agent.platform.browser.HyWebViewEngine
import com.huayu.agent.platform.exec.HyCliInstaller
import com.huayu.agent.platform.exec.HyExecRouter
import com.huayu.agent.platform.exec.HyExtBridgeBackend
import com.huayu.agent.platform.exec.HyRuntimeInstaller
import com.huayu.agent.platform.exec.HySandboxBackend
import com.huayu.agent.platform.exec.HyShellBackend
import com.huayu.agent.platform.exec.HyVmBackend
import com.huayu.agent.platform.hyzuku.AndroidNsdManagerBackend
import com.huayu.agent.platform.hyzuku.DefaultWirelessAdbPairingClient
import com.huayu.agent.platform.hyzuku.HyzukuEngine
import com.huayu.agent.platform.hyzuku.HyzukuKeystoreTlsProvider
import com.huayu.agent.platform.hyzuku.SharedPreferencesHyzukuGrantStore
import com.huayu.agent.platform.hyzuku.WirelessAdbNsdDiscoveryHelper
import com.huayu.agent.platform.keepalive.AlarmSchedulerAdapter
import com.huayu.agent.platform.keepalive.AndroidWakeLockBackend
import com.huayu.agent.platform.keepalive.RefCountWakeLock
import com.huayu.agent.platform.keepalive.VivoKeepAliveGuide
import java.io.File
import org.json.JSONObject

/**
 * HuayuAgent root Application container.
 * Holds platform adapters strictly behind `core-bridge/contracts` with zero `.so` coupling.
 */
class HuayuAgentApplication : Application(), DebugApiHost {
    lateinit var hyzukuTlsProvider: HyzukuKeystoreTlsProvider
        private set

    lateinit var hyzukuEngine: HyzukuEngine
        private set

    lateinit var vivoKeepAliveGuide: VivoKeepAliveGuide
        private set

    lateinit var execRouter: HyExecRouter
        private set

    lateinit var cliInstaller: HyCliInstaller
        private set

    lateinit var accountHomesDir: File
        private set

    lateinit var hyRuntimeInstaller: HyRuntimeInstaller
        private set

    lateinit var browserEngine: HyWebViewEngine
        private set

    lateinit var browserController: HyBrowserSessionController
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
        .put("hyzukuTls", ::hyzukuTlsProvider.isInitialized)
        .put("browserController", ::browserController.isInitialized)
        .put("hyRuntimeInstaller", ::hyRuntimeInstaller.isInitialized)
        .put("cliInstaller", ::cliInstaller.isInitialized)

    override fun onCreate() {
        super.onCreate()
        hyzukuTlsProvider = HyzukuKeystoreTlsProvider()
        val discoveryHelper = getSystemService(NsdManager::class.java)?.let { nsd ->
            WirelessAdbNsdDiscoveryHelper(AndroidNsdManagerBackend(nsd))
        }
        hyzukuEngine = HyzukuEngine(
            context = this,
            pairingClient = DefaultWirelessAdbPairingClient(
                tlsContextFactory = hyzukuTlsProvider,
                discoveryHelper = discoveryHelper,
            ),
            grantStore = SharedPreferencesHyzukuGrantStore(this),
        )
        vivoKeepAliveGuide = VivoKeepAliveGuide(this)
        execRouter = HyExecRouter(
            backends = listOf(
                HyShellBackend(this),
                HySandboxBackend(),
                HyVmBackend(this),
                HyExtBridgeBackend(),
            ),
        )
        accountHomesDir = File(filesDir, ACCOUNTS_DIR)
        cliInstaller = HyCliInstaller(
            router = execRouter,
            metadataDir = File(filesDir, HY_CLI_METADATA_DIR),
        )
        hyRuntimeInstaller = HyRuntimeInstaller(
            installDir = File(noBackupFilesDir, HYRUNTIME_INSTALL_DIR),
        )
        browserEngine = HyWebViewEngine(this)
        browserController = HyBrowserSessionController(
            webViewEngine = browserEngine,
        )
    }

    fun resolveAccountHome(accountId: String, createIfMissing: Boolean = false): File =
        HyCliInstaller.resolveAccountHome(accountHomesDir, accountId, createIfMissing)

    private companion object {
        const val HYRUNTIME_INSTALL_DIR = "hyruntime"
        const val HY_CLI_METADATA_DIR = "hy_cli"
        const val ACCOUNTS_DIR = "accounts"
    }
}
