package com.huayu.agent

import android.app.Application
import android.net.nsd.NsdManager
import android.os.PowerManager
import java.security.MessageDigest
import java.util.Locale
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.runtime.AndroidHostBridge
import com.huayu.agent.bridge.runtime.KeystoreSecretStore
import com.huayu.agent.bridge.runtime.NativeCoreRpcClient
import com.huayu.agent.debugapi.DebugApiHost
import com.huayu.agent.platform.browser.HyBrowserSessionController
import com.huayu.agent.platform.browser.HyWebViewEngine
import com.huayu.agent.platform.exec.HyCliInstaller
import com.huayu.agent.platform.exec.AndroidAvfVmSessionBridge
import com.huayu.agent.platform.exec.AvfHyVmRunner
import com.huayu.agent.platform.exec.HyRuntimeArchiveExtractor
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
        val installDir = File(noBackupFilesDir, HYRUNTIME_INSTALL_DIR)
        hyRuntimeInstaller = HyRuntimeInstaller(installDir)
        val extractor = HyRuntimeArchiveExtractor(installDir)
        val avfRunner = AvfHyVmRunner(
            this, hyRuntimeInstaller, extractor, bridge = AndroidAvfVmSessionBridge(this),
        )
        execRouter = HyExecRouter(
            backends = listOf(
                HyShellBackend(this),
                HySandboxBackend(),
                HyVmBackend(this, vmRunner = avfRunner),
                HyExtBridgeBackend(),
            ),
        )
        accountHomesDir = File(filesDir, ACCOUNTS_DIR)
        cliInstaller = HyCliInstaller(
            router = execRouter,
            metadataDir = File(filesDir, HY_CLI_METADATA_DIR),
        )
        seedBundledHyRuntimeIfNeeded(extractor)
        browserEngine = HyWebViewEngine(this)
        browserController = HyBrowserSessionController(
            webViewEngine = browserEngine,
        )
    }

    fun resolveAccountHome(accountId: String, createIfMissing: Boolean = false): File =
        HyCliInstaller.resolveAccountHome(accountHomesDir, accountId, createIfMissing)

    /**
     * Extracts the bundled ~3.66 MB Alpine aarch64 `HyRuntime` tarball from APK assets into
     * `noBackupFilesDir/hyruntime` on first launch, verifying SHA-256 against `manifest.json`.
     * Zero network required; `HyRuntimeInstaller` remains available for future upgrades.
     */
    private fun seedBundledHyRuntimeIfNeeded(extractor: HyRuntimeArchiveExtractor) {
        Thread({
            runCatching {
                hyRuntimeInstaller.loadInstalledMetadata()?.let { installed ->
                    extractor.extract(hyRuntimeInstaller, installed)
                    return@runCatching
                }
                val manifestRaw = assets.open("$BUNDLED_HYRUNTIME_ASSET_DIR/manifest.json")
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val m = JSONObject(manifestRaw)
                val version = m.getString("version").trim()
                val arch = m.optString("arch", "arm64-v8a").trim()
                val relPath = m.getString("relativePath").trim()
                val expectedSize = m.getLong("compressedSizeBytes")
                val extractedSize = m.getLong("extractedSizeBytes")
                val expectedSha = m.getString("sha256Hex").trim().lowercase(Locale.ROOT)
                require(!relPath.contains("..") && !relPath.startsWith("/"))

                val targetDir = File(noBackupFilesDir, HYRUNTIME_INSTALL_DIR).apply { mkdirs() }
                val targetFile = File(targetDir, relPath)

                val tmpFile = File(targetDir, "$relPath.seed.tmp")
                val digest = MessageDigest.getInstance("SHA-256")
                val assetStream = runCatching {
                    assets.open("$BUNDLED_HYRUNTIME_ASSET_DIR/$relPath.bin")
                }.getOrElse {
                    assets.open("$BUNDLED_HYRUNTIME_ASSET_DIR/$relPath")
                }
                assetStream.use { input ->
                    tmpFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                        }
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (actualSha != expectedSha || tmpFile.length() != expectedSize) {
                    tmpFile.delete()
                    error("Bundled HyRuntime verification failed")
                }
                targetFile.parentFile?.mkdirs()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                val metaFile = File(targetDir, HyRuntimeInstaller.METADATA_FILE_NAME)
                metaFile.writeText(
                    buildString {
                        append("{\n")
                        append("  \"version\": \"").append(version).append("\",\n")
                        append("  \"arch\": \"").append(arch).append("\",\n")
                        append("  \"relativePath\": \"").append(relPath).append("\",\n")
                        append("  \"compressedSizeBytes\": ").append(expectedSize).append(",\n")
                        append("  \"extractedSizeBytes\": ").append(extractedSize).append(",\n")
                        append("  \"sha256Hex\": \"").append(expectedSha).append("\",\n")
                        append("  \"installedAtEpochMs\": ").append(System.currentTimeMillis()).append(",\n")
                        append("  \"mirrorId\": \"bundled-apk\"\n")
                        append("}\n")
                    },
                    Charsets.UTF_8,
                )
                extractor.extract(hyRuntimeInstaller, checkNotNull(hyRuntimeInstaller.loadInstalledMetadata()))
            }.onFailure {
                android.util.Log.e("HyRuntime", "Bundled runtime seed failed: ${it.javaClass.simpleName}")
            }
        }, "hyruntime-bundled-seed").apply { isDaemon = true; start() }
    }

    private companion object {
        const val HYRUNTIME_INSTALL_DIR = "hyruntime"
        const val BUNDLED_HYRUNTIME_ASSET_DIR = "hyruntime"
        const val HY_CLI_METADATA_DIR = "hy_cli"
        const val ACCOUNTS_DIR = "accounts"
    }
}
