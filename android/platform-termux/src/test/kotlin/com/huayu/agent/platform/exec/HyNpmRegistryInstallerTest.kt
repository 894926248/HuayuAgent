package com.huayu.agent.platform.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class HyNpmRegistryInstallerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun installScopedPackageWithSha512AndBinObjectMap() {
        val tgzBytes = buildTarGz(
            TarSpec.dir("package/"),
            TarSpec.dir("package/bin/"),
            TarSpec.file(
                path = "package/package.json",
                content = """
                    {
                      "name": "@openai/codex",
                      "version": "1.2.3",
                      "bin": {
                        "codex": "./bin/codex.js",
                        "codex-aux": "bin/aux.js"
                      }
                    }
                """.trimIndent(),
            ),
            TarSpec.file(
                path = "package/bin/codex.js",
                content = "#!/usr/bin/env node\nconsole.log('codex 1.2.3');\n",
                mode = "0000755",
            ),
            TarSpec.file(
                path = "package/bin/aux.js",
                content = "console.log('aux');\n",
            ),
        )
        val expectedSri = computeSha512Sri(tgzBytes)

        withLocalRegistry { server, baseUrl ->
            val metadataHits = AtomicInteger(0)
            val tarballHits = AtomicInteger(0)
            server.route("/@openai%2Fcodex/latest") {
                metadataHits.incrementAndGet()
                val json = """
                    {
                      "name": "@openai/codex",
                      "version": "1.2.3",
                      "dist": {
                        "tarball": "$baseUrl/tarballs/codex-1.2.3.tgz",
                        "integrity": "$expectedSri",
                        "shasum": "${computeSha1Hex(tgzBytes)}"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/tarballs/codex-1.2.3.tgz") {
                tarballHits.incrementAndGet()
                HttpReply(200, "application/gzip", tgzBytes)
            }

            val installRoot = tempDir.newFolder("npm-root-obj")
            val installer = HyNpmRegistryInstaller(
                installRootDir = installRoot,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
                clockMs = { 1_700_000_000_000L },
            )

            val result = installer.install(packageName = "@openai/codex", versionOrLatest = "latest")
            assertEquals("@openai/codex", result.packageName)
            assertEquals("1.2.3", result.version)
            assertEquals(expectedSri, result.sha512OrShasum)
            assertEquals("bin/codex.js", result.entryJsRelativePath)
            assertTrue(result.installDir.isDirectory)
            assertTrue(result.entryJsPath.isFile)
            assertTrue(result.entryJsPath.readText().contains("codex 1.2.3"))
            assertFalse("Leading package/ prefix must be stripped", File(result.installDir, "package").exists())
            assertTrue(File(result.installDir, "package.json").isFile)
            assertEquals(1, metadataHits.get())
            assertEquals(1, tarballHits.get())

            // Verify explicit binName selection from object map on reinstall (atomic directory swap).
            val auxResult = installer.install(
                packageName = "@openai/codex",
                versionOrLatest = "latest",
                binName = "codex-aux",
            )
            assertEquals("bin/aux.js", auxResult.entryJsRelativePath)
            assertTrue(auxResult.entryJsPath.readText().contains("aux"))
            assertNoStagingArtifactsLeft(installRoot)
        }
    }

    @Test
    fun installUnscopedPackageWithBinStringAndShasumFallback() {
        val tgzBytes = buildTarGz(
            TarSpec.file(
                path = "package/package.json",
                content = """
                    {
                      "name": "tiny-cli",
                      "version": "0.5.0",
                      "bin": "cli/main.js"
                    }
                """.trimIndent(),
            ),
            TarSpec.file(
                path = "package/cli/main.js",
                content = "console.log('tiny-cli');\n",
            ),
        )
        val expectedSha1 = computeSha1Hex(tgzBytes)

        withLocalRegistry { server, baseUrl ->
            server.route("/tiny-cli/0.5.0") {
                // Omit dist.integrity to exercise SHA-1 dist.shasum fallback.
                val json = """
                    {
                      "name": "tiny-cli",
                      "version": "0.5.0",
                      "dist": {
                        "tarball": "$baseUrl/dl/tiny-cli-0.5.0.tgz",
                        "shasum": "$expectedSha1"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/dl/tiny-cli-0.5.0.tgz") {
                HttpReply(200, "application/gzip", tgzBytes)
            }

            val installRoot = tempDir.newFolder("npm-root-str")
            val installer = HyNpmRegistryInstaller(
                installRootDir = installRoot,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
            )

            val result = installer.install(packageName = "tiny-cli", versionOrLatest = "0.5.0")
            assertEquals("tiny-cli", result.packageName)
            assertEquals("0.5.0", result.version)
            assertEquals(expectedSha1, result.sha512OrShasum)
            assertEquals("cli/main.js", result.entryJsRelativePath)
            assertTrue(result.entryJsPath.isFile)
            assertTrue(result.entryJsPath.readText().contains("tiny-cli"))
            assertNoStagingArtifactsLeft(installRoot)
        }
    }

    @Test
    fun mirrorFallbackWhenFirstRegistryReturns500() {
        val tgzBytes = buildTarGz(
            TarSpec.file(
                path = "package/package.json",
                content = """{"name":"@google/gemini-cli","version":"2.0.1","bin":{"gemini":"dist/index.js"}}""",
            ),
            TarSpec.file(
                path = "package/dist/index.js",
                content = "console.log('gemini-cli 2.0.1');\n",
            ),
        )
        val sri = computeSha512Sri(tgzBytes)

        withLocalRegistry { primaryServer, primaryUrl ->
            withLocalRegistry { fallbackServer, fallbackUrl ->
                val primaryHits = AtomicInteger(0)
                val fallbackHits = AtomicInteger(0)

                primaryServer.defaultRoute {
                    primaryHits.incrementAndGet()
                    HttpReply(500, "application/json", """{"error":"upstream 500"}""".toByteArray())
                }
                fallbackServer.route("/@google%2Fgemini-cli/latest") {
                    fallbackHits.incrementAndGet()
                    val json = """
                        {
                          "name": "@google/gemini-cli",
                          "version": "2.0.1",
                          "dist": {
                            "tarball": "$fallbackUrl/pkg/gemini-cli.tgz",
                            "integrity": "$sri"
                          }
                        }
                    """.trimIndent()
                    HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
                }
                fallbackServer.route("/pkg/gemini-cli.tgz") {
                    HttpReply(200, "application/gzip", tgzBytes)
                }

                val installRoot = tempDir.newFolder("npm-fallback")
                val installer = HyNpmRegistryInstaller(
                    installRootDir = installRoot,
                    registries = listOf(primaryUrl, fallbackUrl),
                    allowLoopbackHttp = true,
                    clockMs = { 42L },
                )

                val result = installer.install("@google/gemini-cli")
                assertEquals("2.0.1", result.version)
                assertEquals("dist/index.js", result.entryJsRelativePath)
                assertEquals(1, primaryHits.get())
                assertEquals(1, fallbackHits.get())

                val meta = installer.loadInstalledMetadata("@google/gemini-cli")
                assertNotNull(meta)
                assertEquals(fallbackUrl, meta!!.registryOrigin)
                assertNoStagingArtifactsLeft(installRoot)
            }
        }
    }

    @Test
    fun integrityMismatchIsRejectedAndCleansStagingFiles() {
        val goodTgz = buildTarGz(
            TarSpec.file("package/package.json", """{"name":"demo","version":"1.0.0","bin":"index.js"}"""),
            TarSpec.file("package/index.js", "console.log('good');\n"),
        )
        val tamperedTgz = buildTarGz(
            TarSpec.file("package/package.json", """{"name":"demo","version":"1.0.0","bin":"index.js"}"""),
            TarSpec.file("package/index.js", "console.log('tampered!');\n"),
        )
        val expectedGoodSri = computeSha512Sri(goodTgz)

        withLocalRegistry { server, baseUrl ->
            server.route("/demo/latest") {
                val json = """
                    {
                      "name": "demo",
                      "version": "1.0.0",
                      "dist": {
                        "tarball": "$baseUrl/demo.tgz",
                        "integrity": "$expectedGoodSri"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/demo.tgz") {
                HttpReply(200, "application/gzip", tamperedTgz)
            }

            val installRoot = tempDir.newFolder("npm-mismatch")
            val installer = HyNpmRegistryInstaller(
                installRootDir = installRoot,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
            )

            val exc = assertThrowsNpmException(HyNpmErrorCode.INTEGRITY_MISMATCH) {
                installer.install("demo")
            }
            assertTrue(exc.message.orEmpty().contains("SHA-512"))
            assertFalse("Failed install must not create final installDir", installer.resolveInstallDir("demo").exists())
            assertNull(installer.loadInstalledMetadata("demo"))
            assertNoStagingArtifactsLeft(installRoot)
        }
    }

    @Test
    fun pathTraversalAndMaliciousTarEntriesAreRejected() {
        val maliciousCases = listOf(
            "dotdot-root" to listOf(
                TarSpec.file("../escape.js", "pwn"),
            ),
            "dotdot-under-package" to listOf(
                TarSpec.file("package/../../escape.js", "pwn"),
            ),
            "absolute-path" to listOf(
                TarSpec.file("/etc/evil.js", "pwn"),
            ),
            "embedded-nul" to listOf(
                TarSpec.file("package/ok.js\u0000hidden", "pwn"),
            ),
            "symlink-escape" to listOf(
                TarSpec.file("package/package.json", """{"name":"evil","version":"1.0.0","bin":"index.js"}"""),
                TarSpec.file("package/index.js", "ok"),
                TarSpec.symlink("package/bin/link", "../../../outside"),
            ),
            "absolute-symlink" to listOf(
                TarSpec.file("package/package.json", """{"name":"evil","version":"1.0.0","bin":"index.js"}"""),
                TarSpec.file("package/index.js", "ok"),
                TarSpec.symlink("package/bin/link", "/etc/passwd"),
            ),
            "hardlink-escape" to listOf(
                TarSpec.file("package/package.json", """{"name":"evil","version":"1.0.0","bin":"index.js"}"""),
                TarSpec.file("package/index.js", "ok"),
                TarSpec.hardlink("package/bin/hlink", "../outside"),
            ),
        )

        for ((caseName, specs) in maliciousCases) {
            val tgzBytes = buildTarGz(*specs.toTypedArray())
            val sri = computeSha512Sri(tgzBytes)
            withLocalRegistry { server, baseUrl ->
                server.route("/evil-pkg/latest") {
                    val json = """
                        {
                          "name": "evil-pkg",
                          "version": "1.0.0",
                          "dist": {
                            "tarball": "$baseUrl/evil.tgz",
                            "integrity": "$sri"
                          }
                        }
                    """.trimIndent()
                    HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
                }
                server.route("/evil.tgz") {
                    HttpReply(200, "application/gzip", tgzBytes)
                }

                val installRoot = tempDir.newFolder("npm-malicious-$caseName")
                val installer = HyNpmRegistryInstaller(
                    installRootDir = installRoot,
                    registries = listOf(baseUrl),
                    allowLoopbackHttp = true,
                )

                assertThrowsNpmException(HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION, "Case '$caseName'") {
                    installer.install("evil-pkg")
                }
                assertFalse("Case '$caseName' must not commit installDir", installer.resolveInstallDir("evil-pkg").exists())
                assertFalse("Case '$caseName' must not create escaped file", File(installRoot, "escape.js").exists())
                assertNoStagingArtifactsLeft(installRoot)
            }
        }
    }

    @Test
    fun enforcesTarballByteBudgetAndEntryCountLimit() {
        val tgzBytes = buildTarGz(
            TarSpec.file("package/package.json", """{"name":"budget-pkg","version":"1.0.0","bin":"a.js"}"""),
            TarSpec.file("package/a.js", "a".repeat(256)),
            TarSpec.file("package/b.js", "b".repeat(256)),
        )
        val sri = computeSha512Sri(tgzBytes)

        withLocalRegistry { server, baseUrl ->
            server.route("/budget-pkg/latest") {
                val json = """
                    {
                      "name": "budget-pkg",
                      "version": "1.0.0",
                      "dist": {
                        "tarball": "$baseUrl/budget.tgz",
                        "integrity": "$sri"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/budget.tgz") {
                HttpReply(200, "application/gzip", tgzBytes)
            }

            // 1) Tarball byte budget ceiling exceeded.
            val root1 = tempDir.newFolder("npm-budget-dl")
            val tinyTarballInstaller = HyNpmRegistryInstaller(
                installRootDir = root1,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
                maxTarballBytes = 32L,
            )
            assertThrowsNpmException(HyNpmErrorCode.SIZE_LIMIT_EXCEEDED) {
                tinyTarballInstaller.install("budget-pkg")
            }
            assertNoStagingArtifactsLeft(root1)

            // 2) Extracted byte budget ceiling exceeded.
            val root2 = tempDir.newFolder("npm-budget-extract")
            val tinyExtractInstaller = HyNpmRegistryInstaller(
                installRootDir = root2,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
                maxExtractedBytes = 100L,
            )
            assertThrowsNpmException(HyNpmErrorCode.SIZE_LIMIT_EXCEEDED) {
                tinyExtractInstaller.install("budget-pkg")
            }
            assertNoStagingArtifactsLeft(root2)

            // 3) Entry count ceiling exceeded.
            val root3 = tempDir.newFolder("npm-budget-entries")
            val tinyCountInstaller = HyNpmRegistryInstaller(
                installRootDir = root3,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
                maxEntryCount = 2,
            )
            assertThrowsNpmException(HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION) {
                tinyCountInstaller.install("budget-pkg")
            }
            assertNoStagingArtifactsLeft(root3)
        }
    }

    @Test
    fun metadataPersistenceRoundtripContainsZeroSecrets() {
        val tgzBytes = buildTarGz(
            TarSpec.file(
                path = "package/package.json",
                content = """{"name":"@openai/codex","version":"3.4.5","bin":{"codex":"bin/codex.js"}}""",
            ),
            TarSpec.file(
                path = "package/bin/codex.js",
                content = "console.log('ok');\n",
            ),
        )
        val sri = computeSha512Sri(tgzBytes)

        withLocalRegistry { server, baseUrl ->
            server.route("/@openai%2Fcodex/3.4.5") {
                // Tarball URL includes a query parameter to ensure persisted metadata strips query/path and stores clean origin only.
                val json = """
                    {
                      "name": "@openai/codex",
                      "version": "3.4.5",
                      "dist": {
                        "tarball": "$baseUrl/tarballs/codex.tgz?download_token=secret_should_never_persist",
                        "integrity": "$sri"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/tarballs/codex.tgz") {
                HttpReply(200, "application/gzip", tgzBytes)
            }

            val installRoot = tempDir.newFolder("npm-meta-roundtrip")
            val installer = HyNpmRegistryInstaller(
                installRootDir = installRoot,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
                clockMs = { 1_760_000_000_123L },
            )

            val result = installer.install("@openai/codex", "3.4.5")
            val loaded = installer.loadInstalledMetadata("@openai/codex")
            assertNotNull(loaded)
            assertEquals("@openai/codex", loaded!!.packageName)
            assertEquals("3.4.5", loaded.version)
            assertEquals("packages/@openai/codex", loaded.installDirRelativePath)
            assertEquals("bin/codex.js", loaded.entryJsRelativePath)
            assertEquals(result.sha512OrShasum, loaded.sha512OrShasum)
            assertEquals(baseUrl, loaded.registryOrigin)
            assertEquals(1_760_000_000_123L, loaded.installedAtEpochMs)

            val rawJson = installer.metadataFileFor("@openai/codex").readText(Charsets.UTF_8)
            assertFalse("Metadata JSON must never persist token", rawJson.contains("token", ignoreCase = true))
            assertFalse("Metadata JSON must never persist secret", rawJson.contains("secret", ignoreCase = true))
            assertFalse("Metadata JSON must never persist password", rawJson.contains("password", ignoreCase = true))
            assertFalse("Metadata JSON must never persist apiKey", rawJson.contains("apikey", ignoreCase = true))
            assertFalse("Metadata JSON must never persist query string", rawJson.contains("?"))
        }
    }

    @Test
    fun enforcesHttpsOnlyRegistriesByDefaultAndRejectsInsecureUrlsAndRedirects() {
        assertEquals(
            listOf("https://registry.npmmirror.com", "https://registry.npmjs.org"),
            HyNpmRegistryInstaller.DEFAULT_REGISTRIES,
        )

        val root = tempDir.newFolder("npm-https-policy")

        // Default mode: plain HTTP rejected even for loopback.
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("http://127.0.0.1:8080"))
        }
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("http://registry.npmjs.org"))
        }

        // Loopback mode: non-loopback HTTP, credentialed URLs, and file:// still rejected.
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("http://registry.npmjs.org"), allowLoopbackHttp = true)
        }
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("http://127.0.0.1.evil.com"), allowLoopbackHttp = true)
        }
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("https://user:pass@registry.npmjs.org"))
        }
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("https://registry.npmjs.org?token=abc"))
        }
        assertThrowsIllegalArg {
            HyNpmRegistryInstaller(root, registries = listOf("file:///etc/passwd"), allowLoopbackHttp = true)
        }

        // Redirect to insecure plain HTTP non-loopback host must be blocked.
        withLocalRegistry { server, baseUrl ->
            server.route("/redir-pkg/latest") {
                HttpReply(
                    status = 302,
                    contentType = "text/plain",
                    body = ByteArray(0),
                    headers = mapOf("Location" to "http://evil.example.com/pkg.json"),
                )
            }
            val installer = HyNpmRegistryInstaller(
                installRootDir = root,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
            )
            assertThrowsNpmException(HyNpmErrorCode.INSECURE_URL) {
                installer.install("redir-pkg")
            }
        }
    }

    @Test
    fun supportsPaxLongPathsAndCancellation() {
        val longSubDir = "a".repeat(60) + "/" + "b".repeat(60)
        val longFilePath = "package/$longSubDir/entry.js"
        val tgzBytes = buildTarGz(
            TarSpec.file("package/package.json", """{"name":"pax-pkg","version":"1.0.0","bin":"$longSubDir/entry.js"}"""),
            TarSpec.file(longFilePath, "console.log('pax-ok');\n", usePax = true),
        )
        val sri = computeSha512Sri(tgzBytes)

        withLocalRegistry { server, baseUrl ->
            server.route("/pax-pkg/latest") {
                val json = """
                    {
                      "name": "pax-pkg",
                      "version": "1.0.0",
                      "dist": {
                        "tarball": "$baseUrl/pax.tgz",
                        "integrity": "$sri"
                      }
                    }
                """.trimIndent()
                HttpReply(200, "application/json", json.toByteArray(Charsets.UTF_8))
            }
            server.route("/pax.tgz") {
                HttpReply(200, "application/gzip", tgzBytes)
            }

            val installRoot = tempDir.newFolder("npm-pax-cancel")
            val installer = HyNpmRegistryInstaller(
                installRootDir = installRoot,
                registries = listOf(baseUrl),
                allowLoopbackHttp = true,
            )

            // Cancelled before start.
            assertThrowsNpmException(HyNpmErrorCode.CANCELLED) {
                installer.install("pax-pkg", isCancelled = { true })
            }
            assertFalse(installer.resolveInstallDir("pax-pkg").exists())

            // Full install with PAX long path succeeds.
            val result = installer.install("pax-pkg")
            assertEquals("$longSubDir/entry.js", result.entryJsRelativePath)
            assertTrue(result.entryJsPath.readText().contains("pax-ok"))
            assertNoStagingArtifactsLeft(installRoot)
        }
    }

    // ---- Pure-JDK Local HTTP Test Server (android.jar safe) ----

    private data class HttpReply(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val headers: Map<String, String> = emptyMap(),
    )

    private class LocalHttpServer : Closeable {
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val routes = ConcurrentHashMap<String, (String) -> HttpReply>()
        @Volatile
        private var fallbackHandler: (String) -> HttpReply = {
            HttpReply(404, "application/json", """{"error":"not found"}""".toByteArray())
        }
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool()

        val baseUrl: String
            get() = "http://127.0.0.1:${socket.localPort}"

        init {
            pool.execute {
                while (running.get()) {
                    val client = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute {
                        client.use { conn ->
                            conn.soTimeout = 5_000
                            val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.US_ASCII))
                            val requestLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val rawTarget = requestLine.split(' ').getOrNull(1) ?: "/"
                            val pathOnly = rawTarget.substringBefore('?')
                            val handler = routes[pathOnly] ?: fallbackHandler
                            val reply = handler(rawTarget)
                            val out = conn.getOutputStream()
                            val head = buildString {
                                append("HTTP/1.1 ").append(reply.status).append(' ').append(reasonPhrase(reply.status)).append("\r\n")
                                append("Content-Type: ").append(reply.contentType).append("\r\n")
                                append("Content-Length: ").append(reply.body.size).append("\r\n")
                                for ((k, v) in reply.headers) {
                                    append(k).append(": ").append(v).append("\r\n")
                                }
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(head.toByteArray(Charsets.US_ASCII))
                            out.write(reply.body)
                            out.flush()
                        }
                    }
                }
            }
        }

        fun route(path: String, handler: (rawTarget: String) -> HttpReply) {
            routes[path] = handler
        }

        fun defaultRoute(handler: (rawTarget: String) -> HttpReply) {
            fallbackHandler = handler
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            pool.shutdownNow()
        }

        private fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            302 -> "Found"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Status"
        }
    }

    private fun withLocalRegistry(block: (server: LocalHttpServer, baseUrl: String) -> Unit) {
        LocalHttpServer().use { server ->
            block(server, server.baseUrl)
        }
    }

    private fun computeSha512Sri(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-512").digest(bytes)
        return "sha512-${Base64.getEncoder().encodeToString(digest)}"
    }

    private fun computeSha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun assertNoStagingArtifactsLeft(root: File) {
        val leftover = root.walkTopDown()
            .filter {
                it.name.startsWith(".hy-npm-dl-") ||
                    it.name.startsWith(".hy-npm-stage-") ||
                    it.name.startsWith(".hy-npm-old-") ||
                    it.name.startsWith(".hy-npm-meta-")
            }
            .map { it.relativeTo(root).path }
            .toList()
        assertTrue("Leftover staging files found: $leftover", leftover.isEmpty())
    }

    private fun assertThrowsNpmException(
        expectedCode: HyNpmErrorCode,
        context: String = "",
        block: () -> Unit,
    ): HyNpmInstallException {
        try {
            block()
            fail("Expected HyNpmInstallException($expectedCode) $context")
        } catch (exc: HyNpmInstallException) {
            assertEquals("Unexpected error code $context: ${exc.message}", expectedCode, exc.code)
            return exc
        }
        error("Unreachable")
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    private data class TarSpec(
        val path: String,
        val typeFlag: Char,
        val linkTarget: String = "",
        val content: ByteArray = ByteArray(0),
        val mode: String = "0000644",
        val usePax: Boolean = false,
    ) {
        companion object {
            fun dir(path: String) = TarSpec(path = path, typeFlag = '5', mode = "0000755")
            fun file(path: String, content: String, mode: String = "0000644", usePax: Boolean = false) =
                TarSpec(path = path, typeFlag = '0', content = content.toByteArray(Charsets.UTF_8), mode = mode, usePax = usePax)
            fun symlink(path: String, target: String) =
                TarSpec(path = path, typeFlag = '2', linkTarget = target, mode = "0000777")
            fun hardlink(path: String, target: String) =
                TarSpec(path = path, typeFlag = '1', linkTarget = target, mode = "0000644")
        }
    }

    private fun buildTarGz(vararg specs: TarSpec): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            for (spec in specs) {
                if (spec.usePax) {
                    val paxBody = formatPaxRecord("path", spec.path).toByteArray(Charsets.UTF_8)
                    val paxHeader = buildUstarHeader(
                        name = "PaxHeader/entry",
                        mode = "0000644",
                        size = paxBody.size.toLong(),
                        typeFlag = 'x',
                        linkName = "",
                    )
                    gz.write(paxHeader)
                    gz.write(paxBody)
                    val paxPad = (512 - (paxBody.size % 512)) % 512
                    if (paxPad > 0) gz.write(ByteArray(paxPad))
                }

                val headerName = if (spec.usePax) spec.path.take(90) else spec.path
                val header = buildUstarHeader(
                    name = headerName,
                    mode = spec.mode,
                    size = spec.content.size.toLong(),
                    typeFlag = spec.typeFlag,
                    linkName = spec.linkTarget,
                )
                gz.write(header)
                if (spec.content.isNotEmpty()) {
                    gz.write(spec.content)
                    val pad = (512 - (spec.content.size % 512)) % 512
                    if (pad > 0) gz.write(ByteArray(pad))
                }
            }
            // Standard POSIX tar EOF: two 512-byte zero blocks.
            gz.write(ByteArray(1024))
        }
        return baos.toByteArray()
    }

    private fun formatPaxRecord(key: String, value: String): String {
        val tail = " $key=$value\n"
        var len = tail.toByteArray(Charsets.UTF_8).size + 1
        while (true) {
            val candidate = "$len$tail"
            val actualLen = candidate.toByteArray(Charsets.UTF_8).size
            if (actualLen == len) return candidate
            len = actualLen
        }
    }

    private fun buildUstarHeader(
        name: String,
        mode: String,
        size: Long,
        typeFlag: Char,
        linkName: String,
    ): ByteArray {
        val block = ByteArray(512)
        fun put(offset: Int, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            bytes.copyInto(block, offset)
        }
        put(0, name)
        put(100, mode)
        put(108, "0000000")
        put(116, "0000000")
        put(124, size.toString(8).padStart(11, '0'))
        put(136, "00000000000")
        put(148, "        ")
        block[156] = typeFlag.code.toByte()
        put(157, linkName)
        put(257, "ustar\u000000")
        val sum = block.sumOf { it.toInt() and 0xFF }
        put(148, sum.toString(8).padStart(6, '0') + "\u0000 ")
        return block
    }
}
