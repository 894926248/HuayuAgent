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
import com.huayu.agent.platform.exec.AndroidKeystoreCliSecretVault
import com.huayu.agent.platform.exec.HyLinuxBridgeClient
import com.huayu.agent.platform.exec.HyCliAccountStore
import com.huayu.agent.platform.exec.HyCliSessionRunner
import com.huayu.agent.platform.exec.HyCliInstaller
import com.huayu.agent.platform.exec.HyNodeRunner
import com.huayu.agent.platform.exec.HyNpmRegistryInstaller
import com.huayu.agent.platform.exec.AndroidAvfVmSessionBridge
import com.huayu.agent.platform.exec.AvfHyVmRunner
import com.huayu.agent.platform.exec.HyBackendStatus
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.exec.HyExecRequest
import com.huayu.agent.platform.exec.HyExecResult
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
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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

    lateinit var cliAccounts: HyCliAccountStore
        private set
    lateinit var cliSessions: HyCliSessionRunner
        private set
    lateinit var linuxBridge: HyLinuxBridgeClient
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
            secretStore = KeystoreSecretStore(this),
            alarmScheduler = AlarmSchedulerAdapter(this),
            wakeLockPort = RefCountWakeLock(
                AndroidWakeLockBackend(requireNotNull(getSystemService(PowerManager::class.java))),
            ),
            execHandler = ::handleExecBridgeAction,
            vmHandler = ::handleVmBridgeAction,
            browserHandler = ::handleBrowserBridgeAction,
        )
    }
    private val runtime by lazy { NativeCoreRpcClient(this, host) }
    val rpcClient: CoreRpcClient get() = runtime
    override val coreRpcClient: CoreRpcClient get() = runtime
    override fun planeFor(method: String) = runtime.planeFor(method)
    override val activeWakeLocks: Int get() = host.wakeLockPort.activeHoldCount()
    override fun hostCapabilities(): JSONObject = JSONObject()
        .put("exactAlarms", host.alarmScheduler.canScheduleExactAlarms())
        .put("externalBridges", JSONArray(host.externalBridges.keys.map { it.name }))
        .put("hyzukuTls", ::hyzukuTlsProvider.isInitialized)
        .put("execRouter", ::execRouter.isInitialized)
        .put("execHandler", ::execRouter.isInitialized)
        .put("vmHandler", ::execRouter.isInitialized)
        .put("browserController", ::browserController.isInitialized)
        .put("browserHandler", ::browserController.isInitialized)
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
        val npm = HyNpmRegistryInstaller(installRootDir = File(filesDir, "hyruntime/cli"))
        val node = HyNodeRunner(this)
        val vault = AndroidKeystoreCliSecretVault(this)
        linuxBridge = HyLinuxBridgeClient(File(noBackupFilesDir, "linux-bridge.json"), vault)
        cliAccounts = HyCliAccountStore(File(noBackupFilesDir, "cli-accounts"), vault)
        cliSessions = HyCliSessionRunner(cliAccounts, node, npm)
        cliInstaller = HyCliInstaller(
            linuxBridge = linuxBridge,
            router = execRouter,
            metadataDir = File(filesDir, HY_CLI_METADATA_DIR),
            npmInstaller = npm,
            nodeRunner = node,
        )
        seedBundledHyRuntimeIfNeeded(extractor)
        browserEngine = HyWebViewEngine(this)
        browserController = HyBrowserSessionController(
            webViewEngine = browserEngine,
        )
    }

    fun resolveAccountHome(accountId: String, createIfMissing: Boolean = false): File =
        HyCliInstaller.resolveAccountHome(accountHomesDir, accountId, createIfMissing)

    private fun handleExecBridgeAction(action: String, payload: JSONObject): JSONObject {
        if (!::execRouter.isInitialized) {
            return bridgeError("EXEC_NOT_INITIALIZED", "Exec router is not initialized yet")
        }
        return when (action) {
            "probe_all", "list" -> {
                val statuses = runBlocking { execRouter.probeAll() }
                val backends = JSONObject()
                statuses.forEach { (kind, status) ->
                    backends.put(kind.name, encodeBackendStatus(kind, status))
                }
                JSONObject()
                    .put("ok", true)
                    .put("backends", backends)
            }

            "probe" -> {
                val rawKind = payload.optionalNonBlankString("backend")
                    ?: payload.optionalNonBlankString("kind")
                if (rawKind == null) {
                    val statuses = runBlocking { execRouter.probeAll() }
                    val backends = JSONObject()
                    statuses.forEach { (kind, status) ->
                        backends.put(kind.name, encodeBackendStatus(kind, status))
                    }
                    return JSONObject()
                        .put("ok", true)
                        .put("backends", backends)
                }
                val kind = parseExecBackendKind(rawKind)
                    ?: return bridgeError("INVALID_ARGUMENT", "Unsupported exec backend kind")
                val status = runBlocking { execRouter.probe(kind) }
                encodeBackendStatus(kind, status).put("ok", true)
            }

            "execute", "exec" -> {
                val preferredRaw = payload.optionalNonBlankString("preferredBackend")
                    ?: payload.optionalNonBlankString("backend")
                val preferredBackend = if (preferredRaw != null) {
                    parseExecBackendKind(preferredRaw)
                        ?: return bridgeError("INVALID_ARGUMENT", "Unsupported exec backend kind")
                } else {
                    null
                }
                val request = buildExecRequest(
                    payload = payload,
                    preferredBackend = preferredBackend,
                    defaultAllowFallback = true,
                )
                val result = runBlocking { execRouter.execute(request) }
                encodeExecResult(result)
            }

            "cancel" -> {
                execRouter.cancelActive(payload.optionalNonBlankString("commandId"))
                JSONObject()
                    .put("ok", true)
                    .put("status", "cancel_requested")
            }

            else -> bridgeError("UNSUPPORTED_ACTION", "Unsupported exec action")
        }
    }

    private fun handleVmBridgeAction(action: String, payload: JSONObject): JSONObject {
        if (!::execRouter.isInitialized) {
            return bridgeError("VM_NOT_INITIALIZED", "Exec router is not initialized yet")
        }
        return when (action) {
            "probe", "status" -> {
                val status = runBlocking { execRouter.probe(HyExecBackendKind.HyVm) }
                val hyRuntimeInstalled = ::hyRuntimeInstaller.isInitialized &&
                    hyRuntimeInstaller.loadInstalledMetadata() != null
                encodeBackendStatus(HyExecBackendKind.HyVm, status)
                    .put("ok", true)
                    .put("hyRuntimeInstalled", hyRuntimeInstalled)
            }

            "execute", "exec" -> {
                val request = buildExecRequest(
                    payload = payload,
                    preferredBackend = HyExecBackendKind.HyVm,
                    defaultAllowFallback = false,
                )
                val result = runBlocking { execRouter.execute(request) }
                encodeExecResult(result)
            }

            "cancel" -> {
                execRouter.cancelActive(payload.optionalNonBlankString("commandId"))
                JSONObject()
                    .put("ok", true)
                    .put("backend", HyExecBackendKind.HyVm.name)
                    .put("status", "cancel_requested")
            }

            else -> bridgeError("UNSUPPORTED_ACTION", "Unsupported vm action")
        }
    }

    private fun handleBrowserBridgeAction(action: String, payload: JSONObject): JSONObject {
        if (!::browserController.isInitialized) {
            return bridgeError("BROWSER_NOT_INITIALIZED", "Browser controller is not initialized yet")
        }
        if (action == "sync_site_cookies") {
            val origin = payload.optionalNonBlankString("origin")
                ?: return bridgeError("INVALID_ARGUMENT", "Missing required origin field")
            val targetId = payload.optionalNonBlankString("targetId")
            val summary = runBlocking { browserController.syncSiteCookies(origin, targetId) }
            return JSONObject()
                .put("ok", summary.ok)
                .put("origin", summary.origin)
                .put("syncedCount", summary.syncedCount)
                .put("skippedCount", summary.skippedCount)
                .apply {
                    summary.errorCode?.let { put("code", it) }
                }
        }
        val raw = runBlocking {
            browserController.dispatchRpcJson("browser.$action", payload.toString())
        }
        return JSONObject(raw)
    }

    private fun buildExecRequest(
        payload: JSONObject,
        preferredBackend: HyExecBackendKind?,
        defaultAllowFallback: Boolean,
    ): HyExecRequest = HyExecRequest(
        command = payload.requireNonBlankString("command"),
        args = payload.optionalStringList("args"),
        workingDir = payload.optionalNonBlankString("workingDir"),
        projectId = payload.optionalNonBlankString("projectId"),
        preferredBackend = preferredBackend,
        allowFallback = payload.optBoolean("allowFallback", defaultAllowFallback),
        commandId = payload.optionalNonBlankString("commandId"),
        timeoutMs = payload.optionalPositiveLong("timeoutMs", HyExecRequest.DEFAULT_TIMEOUT_MS),
        maxOutputBytes = payload.optionalPositiveInt("maxOutputBytes", HyExecRequest.DEFAULT_MAX_OUTPUT_BYTES),
    )

    private fun encodeBackendStatus(kind: HyExecBackendKind, status: HyBackendStatus): JSONObject {
        val obj = JSONObject().put("backend", kind.name)
        return when (status) {
            is HyBackendStatus.Available -> obj
                .put("status", "available")
                .apply {
                    status.version?.let { put("version", it) }
                    status.detail?.let { put("detail", it) }
                }

            HyBackendStatus.NotInstalled -> obj.put("status", "not_installed")
            is HyBackendStatus.PermissionDenied -> obj
                .put("status", "permission_denied")
                .put("reasonCode", status.reasonCode)

            is HyBackendStatus.Unsupported -> obj
                .put("status", "unsupported")
                .put("reasonCode", status.reasonCode)

            is HyBackendStatus.Unavailable -> obj
                .put("status", "unavailable")
                .put("reasonCode", status.reasonCode)
        }
    }

    private fun encodeExecResult(result: HyExecResult): JSONObject = JSONObject()
        .put("ok", true)
        .put("backendUsed", result.backendUsed.name)
        .put("exitCode", result.exitCode)
        .put("stdout", result.stdout)
        .put("stderr", result.stderr)
        .put("truncated", result.truncated)
        .put("timedOut", result.timedOut)
        .put("durationMs", result.durationMs)

    private fun parseExecBackendKind(raw: String): HyExecBackendKind? =
        HyExecBackendKind.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

    private fun bridgeError(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)

    private fun JSONObject.requireNonBlankString(key: String): String {
        if (!has(key) || isNull(key)) {
            throw IllegalArgumentException("Missing required string field")
        }
        val value = get(key) as? String
            ?: throw IllegalArgumentException("Expected string field")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Required string field must not be blank")
        }
        return trimmed
    }

    private fun JSONObject.optionalNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = get(key) as? String
            ?: throw IllegalArgumentException("Expected optional string field")
        val trimmed = value.trim()
        return trimmed.ifEmpty { null }
    }

    private fun JSONObject.optionalStringList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val array = get(key) as? JSONArray
            ?: throw IllegalArgumentException("Expected string array field")
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val item = array.get(i) as? String
                    ?: throw IllegalArgumentException("Expected string array element")
                add(item)
            }
        }
    }

    private fun JSONObject.optionalPositiveLong(key: String, defaultValue: Long): Long {
        if (!has(key) || isNull(key)) return defaultValue
        val value = when (val raw = get(key)) {
            is Number -> raw.toLong()
            else -> throw IllegalArgumentException("Expected numeric field")
        }
        if (value <= 0L) {
            throw IllegalArgumentException("Numeric field must be positive")
        }
        return value
    }

    private fun JSONObject.optionalPositiveInt(key: String, defaultValue: Int): Int {
        if (!has(key) || isNull(key)) return defaultValue
        val value = when (val raw = get(key)) {
            is Number -> raw.toInt()
            else -> throw IllegalArgumentException("Expected numeric field")
        }
        if (value <= 0) {
            throw IllegalArgumentException("Numeric field must be positive")
        }
        return value
    }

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
