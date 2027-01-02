package com.huayu.agent.platform.exec

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicBoolean

class HyCliInstallerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private class FakeBackend(
        override val kind: HyExecBackendKind,
        var status: HyBackendStatus = HyBackendStatus.Available(version = "fake/1"),
        val handler: (HyExecRequest) -> HyExecResult = { req ->
            HyExecResult(
                backendUsed = kind,
                exitCode = 0,
                stdout = "",
                stderr = "",
                truncated = false,
                timedOut = false,
                durationMs = 5L,
            )
        },
    ) : HyExecBackend {
        val requests = mutableListOf<HyExecRequest>()
        val cancelledIds = mutableListOf<String?>()

        override suspend fun probeStatus(): HyBackendStatus = status

        override suspend fun execute(request: HyExecRequest): HyExecResult {
            requests.add(request)
            return handler(request)
        }

        override fun cancelActive(commandId: String?) {
            cancelledIds.add(commandId)
        }
    }

    @Test
    fun catalogContainsAllFiveOfficialClisWithHttpsUrlsAndStaticCommands() {
        val expectedIds = setOf("agy", "codex", "claude", "gemini", "opencode")
        assertEquals(expectedIds, HyCliCatalog.entries.map { it.id }.toSet())
        assertEquals(5, HyCliCatalog.entries.size)

        for (entry in HyCliCatalog.entries) {
            assertEquals(entry.id, entry.binaryName)
            assertEquals(listOf("--version"), entry.versionArgs)
            assertTrue(entry.officialUrl.startsWith("https://"))
            HyCliInstaller.validateHttpsUrl(entry.officialUrl)
            assertEquals(entry, HyCliCatalog.findById(entry.id))
            assertEquals(entry, HyCliCatalog.findById(entry.id.uppercase()))

            when (entry.installMethod) {
                HyCliInstallMethod.Npm -> assertNotNull(entry.npmPackage)
                HyCliInstallMethod.Script -> {
                    assertTrue(entry.staticDownloadCommand in HyCliCatalog.allowedStaticCommands())
                    assertTrue(entry.staticInstallCommand in HyCliCatalog.allowedStaticCommands())
                    assertTrue(entry.staticUninstallCommand in HyCliCatalog.allowedStaticCommands())
                    assertTrue(entry.staticDownloadCommand!!.contains("--proto '=https'"))
                }
            }
        }

        assertEquals("@openai/codex", HyCliCatalog.findById("codex")?.npmPackage)
        assertEquals("@google/gemini-cli", HyCliCatalog.findById("gemini")?.npmPackage)
        assertEquals("@anthropic-ai/claude-code", HyCliCatalog.findById("claude")?.npmPackage)
        assertEquals("opencode-ai", HyCliCatalog.findById("opencode")?.npmPackage)
        assertNull(HyCliCatalog.findById("agy")?.npmPackage)
        assertNull(HyCliCatalog.findById("unknown-cli"))
    }

    @Test
    fun httpsOnlyEnforcementRejectsHttpTraversalCredentialsAndInjection() {
        // Valid HTTPS URLs pass.
        HyCliInstaller.validateHttpsUrl("https://antigravity.google/cli")
        HyCliInstaller.validateHttpsUrl("https://registry.npmmirror.com")
        HyCliInstaller.validateHttpsUrl("https://claude.ai/install.sh")

        // Rejected URLs.
        val rejected = listOf(
            "",
            "   ",
            "http://example.com/install.sh",
            "http://127.0.0.1:8080/install.sh",
            "http://localhost/install.sh",
            "ftp://example.com/install.sh",
            "file:///etc/passwd",
            "https://user:pass@example.com/install.sh",
            "https://example.com/a/../b",
            "https://example.com/a/%2e%2e/b",
            "https://example.com/a/%5c/b",
            "https://example.com/install.sh;rm -rf /",
            "https://example.com/\$(whoami)",
            "https://example.com/`id`",
            "https://example.com/a|b",
            "https://example.com/a b",
            "https:///missing-host",
        )
        for (url in rejected) {
            assertThrowsIllegalArg("Should reject URL: $url") {
                HyCliInstaller.validateHttpsUrl(url)
            }
        }
    }

    @Test
    fun resolveAccountHomeEnforcesStrictIdValidationAndBlocksTraversal() {
        val baseDir = tempDir.newFolder("accounts-home")

        val validA = HyCliInstaller.resolveAccountHome(baseDir, "acct_1.prod-us")
        assertEquals(File(baseDir.canonicalFile, "acct_1.prod-us"), validA)
        assertFalse(validA.exists())

        val validB = HyCliInstaller.resolveAccountHome(baseDir, "work-2027", createIfMissing = true)
        assertTrue(validB.isDirectory)
        assertEquals(File(baseDir.canonicalFile, "work-2027"), validB)

        val badIds = listOf(
            "",
            ".",
            "..",
            "a..b",
            "../escape",
            "sub/dir",
            "sub\\dir",
            "acct with space",
            "acct;id",
            "acct\$(id)",
            "acct\u0000name",
            "acct:colon",
            "a".repeat(65),
        )
        for (badId in badIds) {
            assertThrowsIllegalArg("Should reject accountId: $badId") {
                HyCliInstaller.resolveAccountHome(baseDir, badId)
            }
        }
    }

    @Test
    fun scriptCliFullLifecycleInstallVerifyStatusUpgradeUninstall() = runTest {
        var version = "1.0.0"
        var installed = false
        val vmBackend = FakeBackend(HyExecBackendKind.HyVm) { req ->
            when {
                req.command == "sh" && req.args.size == 2 && req.args[0] == "-c" &&
                    req.args[1] == HyCliCatalog.findById("claude")!!.staticDownloadCommand -> {
                    HyExecResult(HyExecBackendKind.HyVm, 0, "downloaded", "", false, false, 10L)
                }
                req.command == "sh" && req.args.size == 2 && req.args[0] == "-c" &&
                    req.args[1] == HyCliCatalog.findById("claude")!!.staticInstallCommand -> {
                    installed = true
                    HyExecResult(HyExecBackendKind.HyVm, 0, "installed", "", false, false, 20L)
                }
                req.command == "sh" && req.args.size == 2 && req.args[0] == "-c" &&
                    req.args[1] == HyCliCatalog.findById("claude")!!.staticUninstallCommand -> {
                    installed = false
                    HyExecResult(HyExecBackendKind.HyVm, 0, "removed", "", false, false, 10L)
                }
                req.command == "claude" && req.args == listOf("--version") -> {
                    if (installed) {
                        HyExecResult(HyExecBackendKind.HyVm, 0, "claude $version\n", "", false, false, 5L)
                    } else {
                        HyExecResult(HyExecBackendKind.HyVm, 127, "", "claude: not found", false, false, 5L)
                    }
                }
                else -> error("Unexpected request: $req")
            }
        }
        val router = HyExecRouter(backends = listOf(vmBackend))
        val metaDir = tempDir.newFolder("cli-meta-script")
        var nowMs = 1_700_000_000_000L
        val installer = HyCliInstaller(router, metaDir, clockMs = { nowMs }, vmSupportsNativeLinuxClis = true)

        // Install
        val events = mutableListOf<HyCliProgress>()
        val installResult = installer.install(
            cliId = "claude",
            onProgress = { events.add(it) },
        )
        assertTrue(installResult is HyCliInstallState.Installed)
        val installedMeta = (installResult as HyCliInstallState.Installed).metadata
        assertEquals("claude 1.0.0", installedMeta.version)
        assertEquals(HyExecBackendKind.HyVm, installedMeta.backend)
        assertEquals(1_700_000_000_000L, installedMeta.installedAtEpochMs)
        assertEquals("claude", installedMeta.binaryName)

        // Verify exact state machine sequence.
        val states = events.map { it.state::class.simpleName }
        assertEquals(
            listOf("Idle", "ResolvingBackend", "Downloading", "Installing", "Verifying", "Installed"),
            states,
        )

        // Check persisted metadata JSON contains only non-secret expected keys.
        val metaFile = File(metaDir, "claude.json")
        assertTrue(metaFile.isFile)
        val rawJson = metaFile.readText(Charsets.UTF_8)
        assertTrue(rawJson.contains("\"version\": \"claude 1.0.0\""))
        assertTrue(rawJson.contains("\"backend\": \"HyVm\""))
        assertTrue(rawJson.contains("\"installedAtEpochMs\": 1700000000000"))
        assertTrue(rawJson.contains("\"binaryName\": \"claude\""))
        assertEquals(installedMeta, installer.loadMetadata("claude"))

        // Check status
        val status = installer.checkStatus("claude")
        assertTrue(status is HyCliStatus.Installed)
        val statusInstalled = status as HyCliStatus.Installed
        assertEquals("claude 1.0.0", statusInstalled.version)
        assertEquals(HyExecBackendKind.HyVm, statusInstalled.backend)
        assertEquals(installedMeta, statusInstalled.metadata)

        // Upgrade
        version = "1.2.3"
        nowMs = 1_700_000_123_000L
        val upgradeResult = installer.upgrade("claude")
        assertTrue(upgradeResult is HyCliInstallState.Installed)
        val upgradedMeta = (upgradeResult as HyCliInstallState.Installed).metadata
        assertEquals("claude 1.2.3", upgradedMeta.version)
        assertEquals(1_700_000_123_000L, upgradedMeta.installedAtEpochMs)

        // Uninstall
        val uninstallResult = installer.uninstall("claude")
        assertEquals(HyCliUninstallResult.Success("claude", HyExecBackendKind.HyVm), uninstallResult)
        assertFalse(metaFile.exists())
        assertNull(installer.loadMetadata("claude"))

        val postStatus = installer.checkStatus("claude")
        assertTrue(postStatus is HyCliStatus.NotInstalled)
    }

    @Test
    fun nativeBridgeLifecycleAndDisconnectedFallback() = runTest {
        val vm = FakeBackend(HyExecBackendKind.HyVm)
        val fixture = BridgeFixture(tempDir.newFolder())
        val installer = HyCliInstaller(HyExecRouter(listOf(vm)), tempDir.newFolder(), linuxBridge = fixture.client)
        fixture.use {
            val installed = installer.install("agy") as HyCliInstallState.Installed
            assertEquals(HyExecBackendKind.HyExtBridge, installed.metadata.backend)
            assertEquals("agy 2.1", installer.loadMetadata("agy")!!.version)
            assertEquals("agy 2.1", (installer.checkStatus("agy") as HyCliStatus.Installed).version)
            assertTrue(installer.upgrade("agy") is HyCliInstallState.Installed)
            assertTrue(installer.uninstall("agy") is HyCliUninstallResult.Success)
            assertNull(installer.loadMetadata("agy"))
        }
        val failure = installer.install("agy") as HyCliInstallState.Failed
        assertTrue(failure.error.message.startsWith("NATIVE_LINUX_TERMINAL_REQUIRED"))
        assertTrue(installer.checkStatus("agy") is HyCliStatus.MissingRuntime)
        assertTrue(installer.uninstall("agy") is HyCliUninstallResult.Failed)
        assertTrue(vm.requests.isEmpty())
    }

    @Test
    fun nativeClisNeverRunThroughEmbeddedNodeMicrodroidOrExternalApps() = runTest {
        val vm = FakeBackend(HyExecBackendKind.HyVm, HyBackendStatus.Available("hyvm-avf/1"))
        val bridge = FakeBackend(HyExecBackendKind.HyExtBridge)
        val installer = HyCliInstaller(
            HyExecRouter(listOf(vm, bridge)), tempDir.newFolder(),
            npmInstaller = HyNpmRegistryInstaller(tempDir.newFolder(), listOf("http://127.0.0.1:1"), allowLoopbackHttp = true),
            nodeRunner = HyNodeRunner { error("Unexpected Node call") },
        )
        for (entry in HyCliCatalog.entries) {
            if (entry.id in setOf("gemini", "codex")) {
                assertEquals(HyCliRuntimeKind.EmbeddedNode, entry.runtimeKind)
                continue
            }
            assertEquals(HyCliRuntimeKind.NativeLinuxTerminal, entry.runtimeKind)
            for (result in listOf(installer.install(entry.id), installer.upgrade(entry.id))) {
                val error = (result as HyCliInstallState.Failed).error
                assertEquals(HyCliErrorCode.MISSING_RUNTIME, error.code)
                assertTrue(error.message.startsWith("NATIVE_LINUX_TERMINAL_REQUIRED: ${entry.displayName}"))
            }
            assertNull(installer.loadMetadata(entry.id))
        }
        assertTrue(vm.requests.isEmpty())
        assertTrue(bridge.requests.isEmpty())
    }

    private fun codexArchive(): ByteArray {
        // Tiny ustar fixture with package/package.json (bin: cli.js) and package/cli.js.
        return Base64.getDecoder().decode(
            "H4sIALAVOGsC/+3TsQrCMBDG8TyKZFKQNmmDgi6+SqxBqjUpVkUQ393YCoKLiwrq/7dcchluuHy1LdZ26dK6q8mqCV68mIpGxrQ1eqxKjfX9fO1rPcqM6CnxAftmZ7dxvPhPJ+ntxsmJnIXaeVumRVi4oxzKg9s2ZfDxRSdZksfOvLzeiqqMn0SeBX7BLfdpt9b3zHia/zx/yL8yRpP/TyiCb0Llkios+7LNfq/L+2BKOAAAAAAAAAAAAAAAAL7ABWLuH8MAKAAA",
        )
    }

    @Test
    fun geminiRunsJsButRejectsNativeNpmBinBeforeNodeVerification() = runTest {
        // Two package tarballs with bin set to cli.mjs and bin/claude.exe, respectively.
        val archives = listOf(
            "H4sIAMDsOGsC/+3TsQrCMBDG8TyKZFLQNK2lgpOvUksI0TaRRl3EdzdqQXBxUUH8/5ZL7oYbjm9XN9vammx3r2oTgxdvppOqLG81ea5aLxaP97Wf59W8ECMtvuAQ93Wf1ov/dJK+7oxcypUNwbYms6Zz3s2a1smpPJo+uuDTOFeFmqfO2l1/aaq6TZRngd825D4bLvqRHS/zX5RP+ddVXpH/b2iCj6E1qg12PIR8QioAAAAAAAAAAAAAAAB+xwXLDp/QACgAAA==",
            "H4sIAMDsOGsC/+3TvQrCMBiF4VyKZNY2aUsHJ2/AG3CLNZRo/2itCOK9G6sIdpZC8X2GnOTLkCGcxmQnk9uweWVw7OpK/Jjy0iQZ0hun0ir97Ie51mkUi4USE+i7s2n98+I/3WRlSivXcpPXdV7YMLelq9wqK5xcyottO1dX/loHURD7yd49T34Ns8L0BxvYq5V3gZl69z78/tFp+69UPOp/pBJN/6ew3dEBAAAAAAAAAAAAAACAOXsAFE3P3wAoAAA=",
        ).map { Base64.getDecoder().decode(it) }
        withRegistry("@google/gemini-cli", archives) { registry ->
            var calls = 0
            val installer = HyCliInstaller(
                HyExecRouter(listOf(FakeBackend(HyExecBackendKind.HyVm) { error("Unexpected VM call") })),
                tempDir.newFolder(), npmInstaller = registry,
                nodeRunner = HyNodeRunner { request ->
                    calls++
                    assertEquals("cli.mjs", File(request.argv[3]).name)
                    HyNodeResult(0, "1.2.3", "", false)
                },
            )
            assertTrue(installer.install("gemini") is HyCliInstallState.Installed)
            val failure = installer.install("gemini") as HyCliInstallState.Failed
            assertEquals(HyCliErrorCode.MISSING_RUNTIME, failure.error.code)
            assertTrue(failure.error.message.startsWith("NATIVE_LINUX_TERMINAL_REQUIRED: Gemini CLI"))
            assertEquals(1, calls)
        }
    }

    private suspend fun withRegistry(
        pkg: String,
        archives: List<ByteArray>,
        test: suspend (HyNpmRegistryInstaller) -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val base = "http://127.0.0.1:${server.localPort}"
            val requests = async(Dispatchers.IO) {
                for (archive in archives) {
                    val sri = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(archive))
                    val manifest = """{"name":"$pkg","version":"1.2.3","dist":{"tarball":"$base/pkg.tgz","integrity":"sha512-$sri"}}"""
                    val latest = "/${pkg.replace("/", "%2F")}/latest"
                    for ((path, bytes) in listOf(latest to manifest.toByteArray(), "/pkg.tgz" to archive)) {
                        server.accept().use { client ->
                            client.soTimeout = 5_000
                            val input = client.getInputStream().bufferedReader()
                            assertEquals(path, input.readLine().split(' ')[1])
                            while (input.readLine().isNotEmpty()) continue
                            val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            client.getOutputStream().write(headers.toByteArray() + bytes)
                        }
                    }
                }
            }
            test(HyNpmRegistryInstaller(tempDir.newFolder("registry"), listOf(base), allowLoopbackHttp = true))
            requests.await()
        }
    }

    @Test
    fun embeddedNpmLifecycleVerifiesNodeWithoutLinuxBackend() = runTest {
        val archive = codexArchive()
        withRegistry("@openai/codex", listOf(archive, archive)) { registry ->
            val metaDir = tempDir.newFolder("meta")
            val router = HyExecRouter(listOf(FakeBackend(HyExecBackendKind.HyVm) { error("Unexpected router call") }))
            val dir = registry.resolveInstallDir("@openai/codex")
            val js = File(dir, "cli.js")
            var response = HyNodeResult(0, "  codex 1.2.3 token=hidden  \n", "", false)
            val runner = HyNodeRunner { request ->
                assertEquals(dir.absolutePath, request.cwd)
                val home = File(metaDir, "probe-homes/codex").canonicalFile
                assertTrue(home.isDirectory)
                val compatFile = File(home, "hy-node-compat.cjs")
                assertTrue(compatFile.isFile)
                assertEquals(
                    listOf("node", "--require", compatFile.absolutePath, js.absolutePath, "--version"),
                    request.argv.toList(),
                )
                assertEquals(listOf("HOME=$home", "GEMINI_CLI_NO_RELAUNCH=1", "NO_COLOR=1"), request.env.toList())
                response
            }
            val installer = HyCliInstaller(router, metaDir, npmInstaller = registry, nodeRunner = runner)
            assertTrue(installer.checkStatus("codex") is HyCliStatus.NotInstalled)
            val result = installer.install("codex")
            assertTrue(result.toString(), result is HyCliInstallState.Installed)
            assertEquals("codex 1.2.3 [REDACTED]", installer.loadMetadata("codex")!!.version)
            response = HyNodeResult(0, "codex live\n", "", false)
            assertEquals("codex live", (installer.checkStatus("codex") as HyCliStatus.Installed).version)
            val offline = HyCliInstaller(router, metaDir, npmInstaller = registry)
            assertEquals("1.2.3", (offline.checkStatus("codex") as HyCliStatus.Installed).version)
            response = HyNodeResult(125, "problem token=hidden " + "x".repeat(300), "  ", false)
            val disconnected = installer.checkStatus("codex") as HyCliStatus.Error
            assertEquals(240, disconnected.error.message.length)
            assertTrue(disconnected.error.message.startsWith("problem [REDACTED]"))
            response = HyNodeResult(1, "ignored", "  failure token=hidden\n", false)
            val failed = installer.upgrade("codex") as HyCliInstallState.Failed
            assertEquals(HyCliErrorCode.VERIFICATION_FAILED, failed.error.code)
            assertEquals("failure [REDACTED]", failed.error.message)
            assertTrue(js.delete())
            assertTrue(installer.checkStatus("codex") is HyCliStatus.NotInstalled)
            assertTrue(installer.uninstall("codex") is HyCliUninstallResult.Success)
            assertFalse(dir.exists())
            assertNull(registry.loadInstalledMetadata("@openai/codex"))
            assertNull(installer.loadMetadata("codex"))
        }
    }

    @Test
    fun npmCliUsesPureArgvMirrorRegistryAndFallsBackToHyExtBridge() = runTest {
        val vmBackend = FakeBackend(
            kind = HyExecBackendKind.HyVm,
            status = HyBackendStatus.Unavailable("HYVM_RUNTIME_NOT_ATTACHED"),
        )
        val bridgeBackend = FakeBackend(
            kind = HyExecBackendKind.HyExtBridge,
            status = HyBackendStatus.Available("ext-ipc/1"),
        ) { req ->
            when (req.command) {
                "npm" -> HyExecResult(HyExecBackendKind.HyExtBridge, 0, "added 1 package", "", false, false, 30L)
                "codex" -> HyExecResult(HyExecBackendKind.HyExtBridge, 0, "codex-cli 0.42.0", "", false, false, 5L)
                else -> error("Unexpected command: ${req.command}")
            }
        }
        val router = HyExecRouter(
            backends = listOf(vmBackend, bridgeBackend),
            policyResolver = HyExecPolicyResolver { HyExecPolicy(allowExternalBridge = false) },
        )
        val installer = HyCliInstaller(router = router, metadataDir = tempDir.newFolder("cli-meta-npm"))

        val result = installer.install(
            cliId = "codex",
            mirrorConfig = HyCliMirrorConfig(preferChinaMirror = true),
        )
        assertTrue(result is HyCliInstallState.Installed)
        val meta = (result as HyCliInstallState.Installed).metadata
        assertEquals(HyExecBackendKind.HyExtBridge, meta.backend)
        assertEquals("codex-cli 0.42.0", meta.version)

        // Verify zero `sh -c` usage and registry passed via argv.
        assertTrue(bridgeBackend.requests.none { it.command == "sh" })
        val npmReq = bridgeBackend.requests.first { it.command == "npm" }
        assertEquals(
            listOf(
                "install",
                "-g",
                "--no-audit",
                "--no-fund",
                "--registry=https://registry.npmmirror.com",
                "@openai/codex",
            ),
            npmReq.args,
        )

        // Upgrade uses @latest and respects custom HTTPS registry.
        val up = installer.upgrade(
            cliId = "codex",
            mirrorConfig = HyCliMirrorConfig(customRegistryUrl = "https://packages.example.com/npm/"),
        )
        assertTrue(up is HyCliInstallState.Installed)
        val upReq = bridgeBackend.requests.last { it.command == "npm" }
        assertTrue(upReq.args.contains("--registry=https://packages.example.com/npm"))
        assertTrue(upReq.args.contains("@openai/codex@latest"))
    }

    @Test
    fun rejectsInsecureMirrorConfigAndInjectionBeforeCallingBackend() = runTest {
        val vmBackend = FakeBackend(HyExecBackendKind.HyVm)
        val router = HyExecRouter(backends = listOf(vmBackend))
        val installer = HyCliInstaller(router = router, metadataDir = tempDir.newFolder("cli-meta-badurl"))

        val httpAttempt = installer.install(
            cliId = "gemini",
            mirrorConfig = HyCliMirrorConfig(customRegistryUrl = "http://evil.example.com/npm"),
        )
        assertTrue(httpAttempt is HyCliInstallState.Failed)
        assertEquals(HyCliErrorCode.INVALID_URL, (httpAttempt as HyCliInstallState.Failed).error.code)

        val injectionAttempt = installer.install(
            cliId = "codex",
            mirrorConfig = HyCliMirrorConfig(customRegistryUrl = "https://registry.example.com/;touch /tmp/pwn"),
        )
        assertTrue(injectionAttempt is HyCliInstallState.Failed)
        assertEquals(HyCliErrorCode.INVALID_URL, (injectionAttempt as HyCliInstallState.Failed).error.code)

        val traversalAttempt = installer.install(
            cliId = "claude",
            mirrorConfig = HyCliMirrorConfig(customRegistryUrl = "https://registry.example.com/a/../b"),
        )
        assertTrue(traversalAttempt is HyCliInstallState.Failed)
        assertEquals(HyCliErrorCode.INVALID_URL, (traversalAttempt as HyCliInstallState.Failed).error.code)

        assertTrue(vmBackend.requests.isEmpty())
    }

    @Test
    fun returnsStructuredMissingRuntimeWhenNoLinuxBackendIsReady() = runTest {
        val shellBackend = FakeBackend(HyExecBackendKind.HyShell)
        val vmBackend = FakeBackend(
            kind = HyExecBackendKind.HyVm,
            status = HyBackendStatus.Unavailable("HYVM_RUNTIME_NOT_ATTACHED"),
        )
        val bridgeBackend = FakeBackend(
            kind = HyExecBackendKind.HyExtBridge,
            status = HyBackendStatus.NotInstalled,
        )
        val router = HyExecRouter(backends = listOf(shellBackend, vmBackend, bridgeBackend))
        val installer = HyCliInstaller(router = router, metadataDir = tempDir.newFolder("cli-meta-noruntime"))

        val installRes = installer.install("agy")
        assertTrue(installRes is HyCliInstallState.Failed)
        val error = (installRes as HyCliInstallState.Failed).error
        assertEquals(HyCliErrorCode.MISSING_RUNTIME, error.code)
        assertTrue(error.message.startsWith("NATIVE_LINUX_TERMINAL_REQUIRED: Antigravity CLI"))
        assertTrue(shellBackend.requests.isEmpty())

        val statusRes = installer.checkStatus("agy")
        assertTrue(statusRes is HyCliStatus.MissingRuntime)
        assertEquals(error.message, (statusRes as HyCliStatus.MissingRuntime).message)

        val uninstallRes = installer.uninstall("agy")
        assertTrue(uninstallRes is HyCliUninstallResult.Failed)
        assertEquals(HyCliErrorCode.MISSING_RUNTIME, (uninstallRes as HyCliUninstallResult.Failed).error.code)

        // Explicitly requesting non-Linux backend is rejected.
        val shellRes = installer.install("agy", preferredBackend = HyExecBackendKind.HyShell)
        assertTrue(shellRes is HyCliInstallState.Failed)
        assertEquals(HyCliErrorCode.UNSUPPORTED_BACKEND, (shellRes as HyCliInstallState.Failed).error.code)
    }

    @Test
    fun cancellationStopsBeforeNextStageAndCancelsActiveCommand() = runTest {
        val cancelled = AtomicBoolean(false)
        val vmBackend = FakeBackend(HyExecBackendKind.HyVm) { req ->
            // Simulate user tapping cancel during download.
            if (req.commandId?.startsWith("hycli-download-") == true) {
                cancelled.set(true)
            }
            HyExecResult(HyExecBackendKind.HyVm, 0, "ok", "", false, false, 10L)
        }
        val router = HyExecRouter(backends = listOf(vmBackend))
        val installer = HyCliInstaller(router, tempDir.newFolder("cli-meta-cancel"), vmSupportsNativeLinuxClis = true)

        val events = mutableListOf<HyCliProgress>()
        val result = installer.install(
            cliId = "opencode",
            onProgress = { events.add(it) },
            isCancelled = { cancelled.get() },
        )
        assertTrue(result is HyCliInstallState.Cancelled)
        assertEquals("Downloading", (result as HyCliInstallState.Cancelled).stage)
        assertEquals(1, vmBackend.requests.size)
        assertEquals(listOf("hycli-download-opencode-install"), vmBackend.cancelledIds)
        assertTrue(events.none { it.state is HyCliInstallState.Installing || it.state is HyCliInstallState.Verifying })

        // Pre-cancelled install executes zero backend commands.
        val vmBackend2 = FakeBackend(HyExecBackendKind.HyVm)
        val installer2 = HyCliInstaller(
            router = HyExecRouter(backends = listOf(vmBackend2)),
            metadataDir = tempDir.newFolder("cli-meta-precancel"),
        )
        val preCancelResult = installer2.install(cliId = "agy", isCancelled = { true })
        assertTrue(preCancelResult is HyCliInstallState.Cancelled)
        assertTrue(vmBackend2.requests.isEmpty())
    }

    @Test
    fun redactsSecretsInErrorDetailsAndMetadataRoundTrips() = runTest {
        val vmBackend = FakeBackend(HyExecBackendKind.HyVm) { req ->
            if (req.command == "npm") {
                HyExecResult(
                    backendUsed = HyExecBackendKind.HyVm,
                    exitCode = 1,
                    stdout = "",
                    stderr = "auth failed Bearer secret_tok_123456 sk-abcdef1234567890 api_key=hunter2",
                    truncated = false,
                    timedOut = false,
                    durationMs = 10L,
                )
            } else {
                HyExecResult(HyExecBackendKind.HyVm, 127, "", "not found", false, false, 5L)
            }
        }
        val installer = HyCliInstaller(
            router = HyExecRouter(backends = listOf(vmBackend)),
            metadataDir = tempDir.newFolder("cli-meta-redact"),
        )
        val failed = installer.install("gemini")
        assertTrue(failed is HyCliInstallState.Failed)
        val msg = (failed as HyCliInstallState.Failed).error.message
        assertFalse(msg.contains("secret_tok_123456"))
        assertFalse(msg.contains("sk-abcdef1234567890"))
        assertFalse(msg.contains("hunter2"))
        assertTrue(msg.contains("[REDACTED]"))

        val meta = HyCliInstallMetadata(
            version = "2.1.0\"rc\\1",
            backend = HyExecBackendKind.HyVm,
            installedAtEpochMs = 1700000000999L,
            binaryName = "gemini",
        )
        val decoded = HyCliInstaller.decodeMetadataJson(HyCliInstaller.encodeMetadataJson(meta))
        assertEquals(meta, decoded)
    }

    private fun assertThrowsIllegalArg(message: String, block: () -> Unit) {
        try {
            block()
            fail(message)
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
