package com.huayu.agent.platform.exec

import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HyRuntimeInstallerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifestFor(
        payload: ByteArray,
        version: String = "1.0.0",
        relativePath: String = "v1.0.0/hyruntime-arm64.tar.zst",
        sha256Override: String? = null,
    ): HyRuntimeManifest = HyRuntimeManifest(
        version = version,
        arch = HyRuntimeManifest.DEFAULT_ARCH,
        compressedSizeBytes = payload.size.toLong(),
        extractedSizeBytes = payload.size.toLong() * 2L,
        sha256Hex = sha256Override ?: sha256Hex(payload),
        relativePath = relativePath,
    )

    @Test
    fun manifestRejectsTraversalAndInvalidSha256() {
        val validHash = "a".repeat(64)
        assertThrowsIllegalArg {
            HyRuntimeManifest(
                version = "1.0.0",
                compressedSizeBytes = 10L,
                extractedSizeBytes = 20L,
                sha256Hex = validHash,
                relativePath = "../escape.tar",
            )
        }
        assertThrowsIllegalArg {
            HyRuntimeManifest(
                version = "1.0.0",
                compressedSizeBytes = 10L,
                extractedSizeBytes = 20L,
                sha256Hex = validHash,
                relativePath = "/abs/path.tar",
            )
        }
        assertThrowsIllegalArg {
            HyRuntimeManifest(
                version = "1.0.0",
                compressedSizeBytes = 10L,
                extractedSizeBytes = 20L,
                sha256Hex = "not-a-hash",
                relativePath = "img.tar",
            )
        }
    }

    @Test
    fun mirrorResolverEnforcesHttpsForNonLoopbackAndAllowsLoopbackHttp() {
        val manifest = manifestFor("abc".toByteArray())

        // Valid HTTPS and loopback HTTP.
        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("https://mirror.example.com/hyruntime")
        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("http://127.0.0.1:8080/hyruntime")
        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("http://localhost:9000/hyruntime")
        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("http://[::1]:8080/hyruntime")

        // Rejected insecure/malformed URLs.
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("http://mirror.example.com/hyruntime")
        }
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("http://127.0.0.1.evil.com/hyruntime")
        }
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("ftp://mirror.example.com/hyruntime")
        }
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("file:///etc/passwd")
        }
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("https://user:pass@mirror.example.com/hyruntime")
        }
        assertThrowsIllegalArg {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl("https://mirror.example.com/a/../b")
        }

        // Ordering: preferChina puts China mirrors before official; custom always comes first.
        val chinaOrder = HyRuntimeMirrorResolver.resolveUrls(
            manifest = manifest,
            preferChina = true,
            customMirrorUrl = "https://custom.example.com/dl",
        )
        assertEquals(HyRuntimeMirrorKind.Custom, chinaOrder[0].mirror.kind)
        assertEquals(HyRuntimeMirrorKind.ChinaMirror, chinaOrder[1].mirror.kind)
        assertEquals(HyRuntimeMirrorKind.Official, chinaOrder[2].mirror.kind)

        val officialOrder = HyRuntimeMirrorResolver.resolveUrls(
            manifest = manifest,
            preferChina = false,
        )
        assertEquals(HyRuntimeMirrorKind.Official, officialOrder[0].mirror.kind)
        assertEquals(HyRuntimeMirrorKind.ChinaMirror, officialOrder[1].mirror.kind)
    }

    @Test
    fun computeResumePlanAndContentRangeParsing() {
        assertEquals(HyRuntimeResumePlan.StartFresh, HyRuntimeInstaller.computeResumePlan(0L, 100L))
        assertEquals(HyRuntimeResumePlan.StartFresh, HyRuntimeInstaller.computeResumePlan(-5L, 100L))
        assertEquals(HyRuntimeResumePlan.Resume(42L), HyRuntimeInstaller.computeResumePlan(42L, 100L))
        assertEquals(HyRuntimeResumePlan.VerifyExisting, HyRuntimeInstaller.computeResumePlan(100L, 100L))
        assertEquals(HyRuntimeResumePlan.RestartOversized(120L), HyRuntimeInstaller.computeResumePlan(120L, 100L))

        assertEquals(42L, HyRuntimeInstaller.parseContentRangeStart("bytes 42-99/100"))
        assertEquals(0L, HyRuntimeInstaller.parseContentRangeStart("bytes 0-10/*"))
        assertNull(HyRuntimeInstaller.parseContentRangeStart("items 42-99/100"))
        assertNull(HyRuntimeInstaller.parseContentRangeStart(null))
    }

    @Test
    fun rejectsCorruptMirrorDeletesPartFileAndFallsBackToHealthyMirror() {
        val goodPayload = "HyRuntime-Verified-Payload-0123456789".toByteArray()
        val badPayload = "HyRuntime-Tampered-Payload-9999999999".toByteArray()
        assertEquals(goodPayload.size, badPayload.size)

        val manifest = manifestFor(goodPayload)
        val requestedUrls = mutableListOf<String>()
        val transport = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse {
                requestedUrls.add(url)
                val body = if (url.contains("bad-mirror")) badPayload else goodPayload
                return HyRuntimeHttpResponse(
                    statusCode = 200,
                    contentLength = body.size.toLong(),
                    body = ByteArrayInputStream(body),
                )
            }
        }

        val installDir = tempDir.newFolder("hyruntime-fallback")
        val installer = HyRuntimeInstaller(installDir = installDir, transport = transport, clockMs = { 123456L })
        val mirrors = listOf(
            HyRuntimeMirror("bad", HyRuntimeMirrorKind.Official, "https://bad-mirror.example.com"),
            HyRuntimeMirror("good", HyRuntimeMirrorKind.ChinaMirror, "https://good-mirror.example.com"),
        )

        val progressEvents = mutableListOf<HyRuntimeProgress>()
        val result = installer.install(
            manifest = manifest,
            mirrors = mirrors,
            progressListener = { progressEvents.add(it) },
        )

        assertTrue(result is HyRuntimeInstallResult.Success)
        val success = result as HyRuntimeInstallResult.Success
        assertEquals("good", success.metadata.mirrorId)
        assertEquals(123456L, success.metadata.installedAtEpochMs)
        assertEquals(2, requestedUrls.size)
        assertArrayEquals(goodPayload, success.imageFile.readBytes())
        assertTrue(progressEvents.isNotEmpty())
        assertTrue(installer.isImageReady(manifest))
        assertFalse(File(success.imageFile.parentFile, "${success.imageFile.name}.part").exists())

        val persisted = installer.loadInstalledMetadata()
        assertNotNull(persisted)
        assertEquals(manifest.version, persisted!!.version)
        assertEquals(manifest.normalizedSha256, persisted.sha256Hex)
    }

    @Test
    fun sha256MismatchDeletesPartFileAndLeavesNoFinalImage() {
        val payload = "TamperedPayloadBytes".toByteArray()
        val manifest = manifestFor(payload, sha256Override = "f".repeat(64))
        val installDir = tempDir.newFolder("hyruntime-corrupt")
        val transport = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse = HyRuntimeHttpResponse(
                statusCode = 200,
                contentLength = payload.size.toLong(),
                body = ByteArrayInputStream(payload),
            )
        }
        val installer = HyRuntimeInstaller(installDir = installDir, transport = transport)
        val mirrors = listOf(
            HyRuntimeMirror("only", HyRuntimeMirrorKind.Official, "https://only.example.com"),
        )

        val result = installer.install(manifest = manifest, mirrors = mirrors)
        assertTrue(result is HyRuntimeInstallResult.HashMismatch)
        val mismatch = result as HyRuntimeInstallResult.HashMismatch
        assertEquals("f".repeat(64), mismatch.expectedSha256)
        assertEquals(sha256Hex(payload), mismatch.actualSha256)

        val target = installer.resolveTargetFile(manifest)
        val part = File(target.parentFile, "${target.name}.part")
        assertFalse(part.exists())
        assertFalse(target.exists())
        assertNull(installer.loadInstalledMetadata())
        assertFalse(installer.isImageReady(manifest))
    }

    @Test
    fun blocksRedirectDowngradeFromHttpsToPlainHttp() {
        val payload = "secret-image".toByteArray()
        val manifest = manifestFor(payload)
        val transport = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse = HyRuntimeHttpResponse(
                statusCode = 302,
                location = "http://evil-downgrade.example.com/image.tar.zst",
            )
        }
        val installer = HyRuntimeInstaller(installDir = tempDir.newFolder("hyruntime-redir"), transport = transport)
        val result = installer.install(
            manifest = manifest,
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://safe.example.com")),
        )
        assertTrue(result is HyRuntimeInstallResult.Failed)
        val failed = result as HyRuntimeInstallResult.Failed
        assertEquals("INSECURE_REDIRECT", failed.attempts.single().outcome)
    }

    @Test
    fun rejectsInsecureCustomMirrorInInstall() {
        val manifest = manifestFor("payload".toByteArray())
        val installer = HyRuntimeInstaller(installDir = tempDir.newFolder("hyruntime-insecure"))
        val result = installer.install(
            manifest = manifest,
            customMirrorUrl = "http://example.com/not-https",
        )
        assertTrue(result is HyRuntimeInstallResult.Failed)
        assertEquals("HYRUNTIME_INSECURE_MIRROR", (result as HyRuntimeInstallResult.Failed).reasonCode)
    }

    @Test
    fun resumesViaHttpRange206OverRealLoopbackHttpServer() {
        val payload = ByteArray(1024) { idx -> (idx % 251).toByte() }
        val manifest = manifestFor(payload, relativePath = "v1.0.0/runtime.bin")
        val seenRangeHeader = arrayOf<String?>(null)
        val hitCount = AtomicInteger(0)

        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            try {
                serverSocket.accept().use { client ->
                    hitCount.incrementAndGet()
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                    val requestLine = reader.readLine().orEmpty()
                    if (!requestLine.startsWith("GET /v1.0.0/runtime.bin ")) {
                        client.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        return@use
                    }
                    var range: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            range = line.substringAfter(':').trim()
                        }
                    }
                    seenRangeHeader[0] = range
                    val out = client.getOutputStream()
                    if (range != null && range.startsWith("bytes=")) {
                        val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                        val slice = payload.copyOfRange(start, payload.size)
                        val headers = buildString {
                            append("HTTP/1.1 206 Partial Content\r\n")
                            append("Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n")
                            append("Content-Length: ${slice.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.write(slice)
                    } else {
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Length: ${payload.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.write(payload)
                    }
                    out.flush()
                }
            } catch (_: Exception) {
                // Socket closed during teardown.
            }
        }

        try {
            val installDir = tempDir.newFolder("hyruntime-resume")
            val installer = HyRuntimeInstaller(installDir = installDir)
            val target = installer.resolveTargetFile(manifest)
            target.parentFile!!.mkdirs()
            val part = File(target.parentFile, "${target.name}.part")
            part.writeBytes(payload.copyOfRange(0, 300))

            val port = serverSocket.localPort
            val result = installer.install(
                manifest = manifest,
                mirrors = listOf(
                    HyRuntimeMirror("loopback", HyRuntimeMirrorKind.Official, "http://127.0.0.1:$port"),
                ),
            )

            assertTrue(result is HyRuntimeInstallResult.Success)
            val success = result as HyRuntimeInstallResult.Success
            assertTrue(success.resumed)
            assertEquals("bytes=300-", seenRangeHeader[0])
            assertEquals(1, hitCount.get())
            assertArrayEquals(payload, success.imageFile.readBytes())
        } finally {
            serverSocket.close()
            serverThread.join(2000L)
        }
    }

    @Test
    fun overwritesPartFileWhenServerIgnoresRangeWith200() {
        val payload = ByteArray(256) { idx -> (idx xor 0x5A).toByte() }
        val manifest = manifestFor(payload, relativePath = "v1.0.0/no-range.bin")
        val installDir = tempDir.newFolder("hyruntime-norange")
        val installer = HyRuntimeInstaller(
            installDir = installDir,
            transport = object : HyRuntimeHttpTransport {
                override fun openGet(
                    url: String,
                    rangeStartBytes: Long,
                    connectTimeoutMs: Int,
                    readTimeoutMs: Int,
                ): HyRuntimeHttpResponse {
                    assertEquals(100L, rangeStartBytes)
                    return HyRuntimeHttpResponse(
                        statusCode = 200,
                        contentLength = payload.size.toLong(),
                        body = ByteArrayInputStream(payload),
                    )
                }
            },
        )
        val target = installer.resolveTargetFile(manifest)
        target.parentFile!!.mkdirs()
        File(target.parentFile, "${target.name}.part").writeBytes(ByteArray(100) { 0x7F })

        val result = installer.install(
            manifest = manifest,
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com")),
        )
        assertTrue(result is HyRuntimeInstallResult.Success)
        val success = result as HyRuntimeInstallResult.Success
        assertFalse(success.resumed)
        assertArrayEquals(payload, success.imageFile.readBytes())
    }

    @Test
    fun cancelTokenStopsDownloadCleanly() {
        val payload = ByteArray(1024) { 1 }
        val manifest = manifestFor(payload)
        val cancelToken = HyRuntimeCancelToken()
        cancelToken.cancel()
        val installer = HyRuntimeInstaller(installDir = tempDir.newFolder("hyruntime-cancel"))
        val result = installer.install(
            manifest = manifest,
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com")),
            cancelToken = cancelToken,
        )
        assertTrue(result is HyRuntimeInstallResult.Cancelled)
    }

    @Test
    fun metadataJsonRoundTripsEscapedFieldsAndRejectsCorruptJson() {
        val metadata = HyRuntimeInstalledMetadata(
            version = "1.2.3-rc1",
            arch = "arm64-v8a",
            relativePath = "v1.2.3/hyruntime.tar.zst",
            compressedSizeBytes = 1024L,
            extractedSizeBytes = 4096L,
            sha256Hex = "a".repeat(64),
            installedAtEpochMs = 1700000000000L,
            mirrorId = "cn\"mirror\\1",
        )
        val json = HyRuntimeInstaller.encodeMetadataJson(metadata)
        val decoded = HyRuntimeInstaller.decodeMetadataJson(json)
        assertEquals(metadata, decoded)

        val dir = tempDir.newFolder("hyruntime-bad-json")
        File(dir, HyRuntimeInstaller.METADATA_FILE_NAME).writeText("{corrupt json")
        assertNull(HyRuntimeInstaller(installDir = dir).loadInstalledMetadata())
    }

    @Test
    fun concurrentInstallsAreSerializedAndLeaveNoStagingFiles() {
        val payloadA = ByteArray(512) { idx -> (idx % 199).toByte() }
        val payloadB = ByteArray(512) { idx -> ((idx * 7) % 199).toByte() }
        val manifestA = manifestFor(payloadA, version = "1.0.0", relativePath = "v1/runtime.bin")
        val manifestB = manifestFor(payloadB, version = "1.0.0", relativePath = "v1/runtime.bin")
        val installDir = tempDir.newFolder("hyruntime-concurrent")

        val activeDownloads = AtomicInteger(0)
        val maxActiveDownloads = AtomicInteger(0)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val resultA = AtomicReference<HyRuntimeInstallResult?>()
        val resultB = AtomicReference<HyRuntimeInstallResult?>()

        val transportA = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse {
                val active = activeDownloads.incrementAndGet()
                maxActiveDownloads.accumulateAndGet(active, ::maxOf)
                firstEntered.countDown()
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    return HyRuntimeHttpResponse(
                        statusCode = 200,
                        contentLength = payloadA.size.toLong(),
                        body = ByteArrayInputStream(payloadA),
                    )
                } finally {
                    activeDownloads.decrementAndGet()
                }
            }
        }
        val transportB = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse {
                val active = activeDownloads.incrementAndGet()
                maxActiveDownloads.accumulateAndGet(active, ::maxOf)
                try {
                    return HyRuntimeHttpResponse(
                        statusCode = 200,
                        contentLength = payloadB.size.toLong(),
                        body = ByteArrayInputStream(payloadB),
                    )
                } finally {
                    activeDownloads.decrementAndGet()
                }
            }
        }

        val installerA = HyRuntimeInstaller(installDir = installDir, transport = transportA, clockMs = { 100L })
        val installerB = HyRuntimeInstaller(installDir = installDir, transport = transportB, clockMs = { 200L })
        val mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com"))

        val t1 = thread {
            resultA.set(installerA.install(manifest = manifestA, mirrors = mirrors))
        }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
        val t2 = thread {
            resultB.set(installerB.install(manifest = manifestB, mirrors = mirrors))
        }
        // Give thread 2 time to contend on the per-target lock before releasing thread 1.
        Thread.sleep(150L)
        releaseFirst.countDown()
        t1.join(5000L)
        t2.join(5000L)

        assertTrue(resultA.get() is HyRuntimeInstallResult.Success)
        assertTrue(resultB.get() is HyRuntimeInstallResult.Success)
        assertEquals(1, maxActiveDownloads.get())

        val target = installerA.resolveTargetFile(manifestA)
        val finalBytes = target.readBytes()
        val metadata = installerA.loadInstalledMetadata()
        assertNotNull(metadata)
        // Final bytes and metadata must match the same winning install (no cross-commit).
        assertEquals(sha256Hex(finalBytes), metadata!!.sha256Hex)
        assertTrue(
            finalBytes.contentEquals(payloadA) || finalBytes.contentEquals(payloadB),
        )

        val leftovers = installDir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".tmp") || it.name.endsWith(".part")) }
            .toList()
        assertTrue("Unexpected leftover staging/part files: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun externalMutationOfPartFileMidDownloadDoesNotCorruptCommittedImage() {
        val payload = ByteArray(400) { idx -> (idx xor 0x33).toByte() }
        val manifest = manifestFor(payload, relativePath = "v1/toctou.bin")
        val installDir = tempDir.newFolder("hyruntime-toctou")
        val target = HyRuntimeInstaller(installDir = installDir).resolveTargetFile(manifest)
        target.parentFile!!.mkdirs()
        val partFile = File(target.parentFile, "${target.name}.part")
        partFile.writeBytes(payload.copyOfRange(0, 128))

        val transport = object : HyRuntimeHttpTransport {
            override fun openGet(
                url: String,
                rangeStartBytes: Long,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): HyRuntimeHttpResponse {
                assertEquals(128L, rangeStartBytes)
                // Simulate concurrent external tampering of the shared .part file during download.
                partFile.writeBytes(ByteArray(payload.size) { 0x42 })
                val slice = payload.copyOfRange(128, payload.size)
                return HyRuntimeHttpResponse(
                    statusCode = 206,
                    contentRange = "bytes 128-${payload.size - 1}/${payload.size}",
                    contentLength = slice.size.toLong(),
                    body = ByteArrayInputStream(slice),
                )
            }
        }

        val installer = HyRuntimeInstaller(installDir = installDir, transport = transport)
        val result = installer.install(
            manifest = manifest,
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com")),
        )
        assertTrue(result is HyRuntimeInstallResult.Success)
        assertTrue((result as HyRuntimeInstallResult.Success).resumed)
        assertArrayEquals(payload, target.readBytes())
        assertFalse(partFile.exists())
        val leftoverTmp = installDir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
        assertTrue("Unexpected leftover tmp files: $leftoverTmp", leftoverTmp.isEmpty())
    }

    @Test
    fun stagingFileIsCleanedUpOnHashMismatchAndMidStreamCancel() {
        val payload = ByteArray(256) { idx -> idx.toByte() }
        val mismatchManifest = manifestFor(payload, sha256Override = "0".repeat(64))
        val mismatchDir = tempDir.newFolder("hyruntime-cleanup-mismatch")
        val mismatchInstaller = HyRuntimeInstaller(
            installDir = mismatchDir,
            transport = object : HyRuntimeHttpTransport {
                override fun openGet(
                    url: String,
                    rangeStartBytes: Long,
                    connectTimeoutMs: Int,
                    readTimeoutMs: Int,
                ): HyRuntimeHttpResponse = HyRuntimeHttpResponse(
                    statusCode = 200,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
        )
        val mismatchResult = mismatchInstaller.install(
            manifest = mismatchManifest,
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com")),
        )
        assertTrue(mismatchResult is HyRuntimeInstallResult.HashMismatch)
        assertTrue(mismatchDir.walkTopDown().none { it.isFile && it.name.endsWith(".tmp") })

        val cancelDir = tempDir.newFolder("hyruntime-cleanup-cancel")
        val cancelToken = HyRuntimeCancelToken()
        val cancelInstaller = HyRuntimeInstaller(
            installDir = cancelDir,
            transport = object : HyRuntimeHttpTransport {
                override fun openGet(
                    url: String,
                    rangeStartBytes: Long,
                    connectTimeoutMs: Int,
                    readTimeoutMs: Int,
                ): HyRuntimeHttpResponse = HyRuntimeHttpResponse(
                    statusCode = 200,
                    contentLength = payload.size.toLong(),
                    body = ByteArrayInputStream(payload),
                )
            },
        )
        val cancelResult = cancelInstaller.install(
            manifest = manifestFor(payload),
            mirrors = listOf(HyRuntimeMirror("m", HyRuntimeMirrorKind.Official, "https://example.com")),
            cancelToken = cancelToken,
            progressListener = { cancelToken.cancel() },
        )
        assertTrue(cancelResult is HyRuntimeInstallResult.Cancelled)
        assertTrue(cancelDir.walkTopDown().none { it.isFile && it.name.endsWith(".tmp") })
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
