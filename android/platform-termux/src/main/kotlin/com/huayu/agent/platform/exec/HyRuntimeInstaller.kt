package com.huayu.agent.platform.exec

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Signed/pinned manifest describing a downloadable `HyRuntime` microVM image.
 * Never embeds Ubuntu/proot/QEMU binaries inside the APK.
 */
data class HyRuntimeManifest(
    val version: String,
    val arch: String = DEFAULT_ARCH,
    val compressedSizeBytes: Long,
    val extractedSizeBytes: Long,
    val sha256Hex: String,
    val relativePath: String,
) {
    val normalizedSha256: String
        get() = sha256Hex.lowercase(Locale.ROOT)

    init {
        require(VERSION_REGEX.matches(version)) {
            "HyRuntimeManifest version contains invalid characters"
        }
        require(ARCH_REGEX.matches(arch)) {
            "HyRuntimeManifest arch contains invalid characters"
        }
        require(compressedSizeBytes > 0L) {
            "HyRuntimeManifest compressedSizeBytes must be positive"
        }
        require(extractedSizeBytes > 0L) {
            "HyRuntimeManifest extractedSizeBytes must be positive"
        }
        require(SHA256_REGEX.matches(sha256Hex)) {
            "HyRuntimeManifest sha256Hex must be exactly 64 hex characters"
        }
        validateRelativePath(relativePath)
    }

    companion object {
        const val DEFAULT_ARCH: String = "arm64-v8a"
        private val VERSION_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
        private val ARCH_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$")
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val PATH_SEGMENT_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

        private fun validateRelativePath(path: String) {
            require(path.isNotBlank()) { "HyRuntimeManifest relativePath must not be blank" }
            require(!path.startsWith("/") && !path.startsWith("\\")) {
                "HyRuntimeManifest relativePath must be relative"
            }
            require(!path.contains('\\') && !path.contains('\u0000') && !path.contains(':')) {
                "HyRuntimeManifest relativePath contains forbidden characters"
            }
            val segments = path.split('/')
            require(segments.isNotEmpty() && segments.all { it != "." && it != ".." && PATH_SEGMENT_REGEX.matches(it) }) {
                "HyRuntimeManifest relativePath contains invalid segments"
            }
        }
    }
}

/**
 * Mirror classification supported by [HyRuntimeMirrorResolver].
 */
enum class HyRuntimeMirrorKind {
    Official,
    ChinaMirror,
    Custom,
}

/**
 * Mirror endpoint descriptor without embedded secrets or query tokens.
 */
data class HyRuntimeMirror(
    val id: String,
    val kind: HyRuntimeMirrorKind,
    val baseUrl: String,
) {
    init {
        require(id.isNotBlank() && !id.contains('\u0000')) { "Mirror id must not be blank" }
        require(baseUrl.isNotBlank()) { "Mirror baseUrl must not be blank" }
    }
}

/**
 * Resolved candidate download URL paired with its originating [HyRuntimeMirror].
 */
data class HyRuntimeResolvedMirror(
    val mirror: HyRuntimeMirror,
    val url: String,
)

/**
 * Resolves ordered mirror URLs while enforcing HTTPS for all non-loopback hosts.
 */
object HyRuntimeMirrorResolver {
    const val DEFAULT_OFFICIAL_BASE_URL: String =
        "https://github.com/894926248/HuayuAgent/releases/download/hyruntime-v0.1.0"

    val DEFAULT_CHINA_MIRRORS: List<HyRuntimeMirror> = listOf(
        HyRuntimeMirror(
            id = "cn-ghproxy",
            kind = HyRuntimeMirrorKind.ChinaMirror,
            baseUrl = "https://ghproxy.net/https://github.com/894926248/HuayuAgent/releases/download/hyruntime-v0.1.0",
        ),
    )

    private val LOOPBACK_HOSTS: Set<String> = setOf(
        "localhost",
        "127.0.0.1",
        "::1",
        "[::1]",
    )

    fun defaultMirrors(
        officialBaseUrl: String = DEFAULT_OFFICIAL_BASE_URL,
        chinaMirrors: List<HyRuntimeMirror> = DEFAULT_CHINA_MIRRORS,
    ): List<HyRuntimeMirror> = buildList {
        add(
            HyRuntimeMirror(
                id = "official",
                kind = HyRuntimeMirrorKind.Official,
                baseUrl = officialBaseUrl,
            ),
        )
        addAll(chinaMirrors)
    }

    /**
     * Validates that [rawUrl] is a well-formed HTTPS URL, or HTTP strictly targeting loopback.
     * Rejects embedded userInfo credentials, control characters, non-HTTP schemes, and `..` segments.
     */
    fun validateHttpsOrLoopbackUrl(rawUrl: String): URI {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Mirror URL must not be blank" }
        require(trimmed.none { it <= ' ' || it == '\u007F' }) {
            "Mirror URL must not contain whitespace or control characters"
        }
        val uri = try {
            URI(trimmed)
        } catch (exc: Exception) {
            throw IllegalArgumentException("Malformed mirror URL: ${exc.message}", exc)
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: throw IllegalArgumentException("Mirror URL missing scheme")
        val host = uri.host?.lowercase(Locale.ROOT)
            ?: throw IllegalArgumentException("Mirror URL missing host")
        require(uri.rawUserInfo == null) {
            "Mirror URL must not embed credentials"
        }
        when (scheme) {
            "https" -> Unit
            "http" -> require(isLoopbackHost(host)) {
                "Plain HTTP mirror URLs are only allowed for loopback hosts (got '$host')"
            }
            else -> throw IllegalArgumentException("Unsupported mirror URL scheme '$scheme'")
        }
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isNotEmpty()) {
            require(!rawPath.contains('\\')) { "Mirror URL path must not contain backslashes" }
            val segments = rawPath.split('/')
            require(segments.none { it == ".." }) { "Mirror URL path must not contain '..'" }
        }
        return uri
    }

    fun isLoopbackHost(host: String): Boolean =
        host.lowercase(Locale.ROOT) in LOOPBACK_HOSTS

    /**
     * Builds ordered, validated candidate download URLs for [manifest].
     * When [customMirrorUrl] is supplied, it is validated strictly and tried first.
     */
    fun resolveUrls(
        manifest: HyRuntimeManifest,
        mirrors: List<HyRuntimeMirror> = defaultMirrors(),
        customMirrorUrl: String? = null,
        preferChina: Boolean = false,
    ): List<HyRuntimeResolvedMirror> {
        val ordered = buildList {
            if (!customMirrorUrl.isNullOrBlank()) {
                validateHttpsOrLoopbackUrl(customMirrorUrl)
                add(
                    HyRuntimeMirror(
                        id = "custom",
                        kind = HyRuntimeMirrorKind.Custom,
                        baseUrl = customMirrorUrl.trim(),
                    ),
                )
            }
            if (preferChina) {
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.ChinaMirror })
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.Official })
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.Custom })
            } else {
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.Official })
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.ChinaMirror })
                addAll(mirrors.filter { it.kind == HyRuntimeMirrorKind.Custom })
            }
        }

        val seenUrls = HashSet<String>()
        val resolved = ArrayList<HyRuntimeResolvedMirror>(ordered.size)
        for (mirror in ordered) {
            validateHttpsOrLoopbackUrl(mirror.baseUrl)
            val normalizedBase = mirror.baseUrl.trimEnd('/')
            val fullUrl = "$normalizedBase/${manifest.relativePath}"
            validateHttpsOrLoopbackUrl(fullUrl)
            if (seenUrls.add(fullUrl)) {
                resolved.add(HyRuntimeResolvedMirror(mirror = mirror, url = fullUrl))
            }
        }
        require(resolved.isNotEmpty()) { "At least one valid mirror URL is required" }
        return resolved
    }
}

/**
 * Resume action derived from the existing `.part` file size and expected manifest size.
 */
sealed interface HyRuntimeResumePlan {
    data object StartFresh : HyRuntimeResumePlan
    data class Resume(val offsetBytes: Long) : HyRuntimeResumePlan
    data object VerifyExisting : HyRuntimeResumePlan
    data class RestartOversized(val existingBytes: Long) : HyRuntimeResumePlan
}

/**
 * Download progress snapshot emitted during streaming downloads.
 */
data class HyRuntimeProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val mirrorId: String,
    val resumedFromBytes: Long,
)

/**
 * Listener invoked on progress updates during [HyRuntimeInstaller.install].
 */
fun interface HyRuntimeProgressListener {
    fun onProgress(progress: HyRuntimeProgress)
}

/**
 * Thread-safe cooperative cancellation token for [HyRuntimeInstaller.install].
 */
class HyRuntimeCancelToken {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    fun isCancelled(): Boolean = cancelled.get()

    fun reset() {
        cancelled.set(false)
    }
}

/**
 * Non-secret metadata persisted locally after SHA-256 verification succeeds.
 */
data class HyRuntimeInstalledMetadata(
    val version: String,
    val arch: String,
    val relativePath: String,
    val compressedSizeBytes: Long,
    val extractedSizeBytes: Long,
    val sha256Hex: String,
    val installedAtEpochMs: Long,
    val mirrorId: String,
)

/**
 * Single mirror attempt summary included in failure diagnostics.
 */
data class HyRuntimeMirrorAttempt(
    val mirrorId: String,
    val outcome: String,
)

/**
 * Outcome returned by [HyRuntimeInstaller.install].
 */
sealed interface HyRuntimeInstallResult {
    data class Success(
        val imageFile: File,
        val metadata: HyRuntimeInstalledMetadata,
        val resumed: Boolean,
    ) : HyRuntimeInstallResult

    data class Cancelled(val partialBytes: Long) : HyRuntimeInstallResult

    data class HashMismatch(
        val expectedSha256: String,
        val actualSha256: String,
        val mirrorId: String,
    ) : HyRuntimeInstallResult

    data class Failed(
        val reasonCode: String,
        val detail: String,
        val attempts: List<HyRuntimeMirrorAttempt>,
    ) : HyRuntimeInstallResult
}

/**
 * Minimal HTTP response wrapper allowing clean mocking/testing on pure JVM.
 */
class HyRuntimeHttpResponse(
    val statusCode: Int,
    val contentRange: String? = null,
    val contentLength: Long = -1L,
    val location: String? = null,
    val body: InputStream? = null,
    private val closer: () -> Unit = {},
) : Closeable {
    override fun close() {
        runCatching { body?.close() }
        runCatching { closer() }
    }
}

/**
 * Injectable HTTP transport used by [HyRuntimeInstaller].
 */
interface HyRuntimeHttpTransport {
    fun openGet(
        url: String,
        rangeStartBytes: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HyRuntimeHttpResponse
}

/**
 * Default [HyRuntimeHttpTransport] backed by `java.net.HttpURLConnection`.
 * Disables automatic redirects so [HyRuntimeInstaller] validates every redirect hop against HTTPS policy.
 */
class HttpUrlConnectionTransport : HyRuntimeHttpTransport {
    override fun openGet(
        url: String,
        rangeStartBytes: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HyRuntimeHttpResponse {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
            if (rangeStartBytes > 0L) {
                setRequestProperty("Range", "bytes=$rangeStartBytes-")
            }
        }
        val statusCode = connection.responseCode
        val contentRange = connection.getHeaderField("Content-Range")
        val contentLength = connection.contentLengthLong
        val location = connection.getHeaderField("Location")
        val stream = if (statusCode in 200..299) {
            runCatching { connection.inputStream }.getOrNull()
        } else {
            null
        }
        return HyRuntimeHttpResponse(
            statusCode = statusCode,
            contentRange = contentRange,
            contentLength = contentLength,
            location = location,
            body = stream,
            closer = { connection.disconnect() },
        )
    }
}

/**
 * Resumable `HyRuntime` image installer with:
 * - Multi-mirror fallback (`official`, `ChinaMirror`, `custom`) enforcing HTTPS for non-loopback hosts
 * - Manual redirect validation preventing HTTPS -> plain HTTP downgrade
 * - Cooperative cancellation and streaming progress callbacks
 * - Per-target serialization with unique private staging temp files (prevents TOCTOU races)
 * - Atomic staged temp -> final rename
 * - Mandatory streaming SHA-256 verification (immediately deletes staging/corrupt `.part` on mismatch)
 * - Lightweight non-secret JSON metadata persistence under [installDir]
 */
class HyRuntimeInstaller(
    private val installDir: File,
    private val transport: HyRuntimeHttpTransport = HttpUrlConnectionTransport(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) {
    /**
     * Resolves and verifies that the final image target path stays strictly within [installDir].
     */
    fun resolveTargetFile(manifest: HyRuntimeManifest): File {
        val canonicalRoot = ensureInstallDir()
        val candidate = File(canonicalRoot, manifest.relativePath)
        val canonicalCandidate = candidate.canonicalFile
        val rootPath = canonicalRoot.toPath().normalize()
        val candidatePath = canonicalCandidate.toPath().normalize()
        require(candidatePath.startsWith(rootPath) && candidatePath != rootPath) {
            "HyRuntime target path escapes installDir"
        }
        return canonicalCandidate
    }

    /**
     * Downloads, verifies SHA-256, atomically commits the image, and persists metadata JSON.
     */
    fun install(
        manifest: HyRuntimeManifest,
        mirrors: List<HyRuntimeMirror> = HyRuntimeMirrorResolver.defaultMirrors(),
        customMirrorUrl: String? = null,
        preferChina: Boolean = false,
        cancelToken: HyRuntimeCancelToken = HyRuntimeCancelToken(),
        progressListener: HyRuntimeProgressListener? = null,
    ): HyRuntimeInstallResult {
        if (cancelToken.isCancelled()) {
            return HyRuntimeInstallResult.Cancelled(partialBytes = 0L)
        }

        val resolvedMirrors = try {
            HyRuntimeMirrorResolver.resolveUrls(
                manifest = manifest,
                mirrors = mirrors,
                customMirrorUrl = customMirrorUrl,
                preferChina = preferChina,
            )
        } catch (exc: IllegalArgumentException) {
            return HyRuntimeInstallResult.Failed(
                reasonCode = "HYRUNTIME_INSECURE_MIRROR",
                detail = exc.message ?: "Invalid mirror configuration",
                attempts = emptyList(),
            )
        }

        val targetFile = try {
            resolveTargetFile(manifest)
        } catch (exc: Exception) {
            return HyRuntimeInstallResult.Failed(
                reasonCode = "HYRUNTIME_PATH_ERROR",
                detail = exc.message ?: "Unable to resolve install target",
                attempts = emptyList(),
            )
        }

        return withLock(
            key = targetFile.canonicalPath,
            onInterrupted = { HyRuntimeInstallResult.Cancelled(partialBytes = 0L) },
        ) {
            if (cancelToken.isCancelled()) {
                return@withLock HyRuntimeInstallResult.Cancelled(partialBytes = 0L)
            }

            val parentDir = targetFile.parentFile ?: ensureInstallDir()
            if (!parentDir.exists()) {
                parentDir.mkdirs()
            }
            val partFile = File(parentDir, "${targetFile.name}$PART_SUFFIX")

            // Fast path: move existing complete .part file into a private immutable staging file
            // and verify SHA-256 before committing to targetFile.
            if (partFile.isFile) {
                when (computeResumePlan(partFile.length(), manifest.compressedSizeBytes)) {
                    is HyRuntimeResumePlan.VerifyExisting -> {
                        var stagingFile: File? = null
                        var committed = false
                        try {
                            stagingFile = createPrivateTempFile(parentDir, "${targetFile.name}.stage.")
                            atomicMove(partFile, stagingFile)
                            val actual = computeSha256Hex(stagingFile)
                            if (constantTimeHexEquals(actual, manifest.normalizedSha256)) {
                                progressListener?.onProgress(
                                    HyRuntimeProgress(
                                        downloadedBytes = manifest.compressedSizeBytes,
                                        totalBytes = manifest.compressedSizeBytes,
                                        mirrorId = "local-cache",
                                        resumedFromBytes = manifest.compressedSizeBytes,
                                    ),
                                )
                                committed = true
                                return@withLock commitVerifiedFile(
                                    stagingFile = stagingFile,
                                    partFile = partFile,
                                    targetFile = targetFile,
                                    manifest = manifest,
                                    mirrorId = "local-cache",
                                    resumed = true,
                                )
                            }
                        } catch (_: IOException) {
                            runCatching { Files.deleteIfExists(partFile.toPath()) }
                        } finally {
                            if (!committed) {
                                stagingFile?.let { runCatching { Files.deleteIfExists(it.toPath()) } }
                            }
                        }
                    }
                    is HyRuntimeResumePlan.RestartOversized -> {
                        runCatching { Files.deleteIfExists(partFile.toPath()) }
                    }
                    is HyRuntimeResumePlan.StartFresh,
                    is HyRuntimeResumePlan.Resume,
                    -> Unit
                }
            }

            val attempts = ArrayList<HyRuntimeMirrorAttempt>(resolvedMirrors.size)
            var lastHashMismatch: HyRuntimeInstallResult.HashMismatch? = null
            var lastFailureDetail = "All mirrors failed"

            for (candidate in resolvedMirrors) {
                if (cancelToken.isCancelled()) {
                    return@withLock HyRuntimeInstallResult.Cancelled(partialBytes = 0L)
                }

                val stagingFile = try {
                    createPrivateTempFile(parentDir, "${targetFile.name}.stage.")
                } catch (exc: IOException) {
                    return@withLock HyRuntimeInstallResult.Failed(
                        reasonCode = "HYRUNTIME_STAGING_ERROR",
                        detail = exc.message ?: "Unable to create private staging file",
                        attempts = attempts,
                    )
                }

                var committed = false
                try {
                    seedStagingFromPartFile(
                        partFile = partFile,
                        stagingFile = stagingFile,
                        expectedSizeBytes = manifest.compressedSizeBytes,
                    )

                    val attemptResult = downloadFromMirror(
                        candidate = candidate,
                        manifest = manifest,
                        stagingFile = stagingFile,
                        partFile = partFile,
                        cancelToken = cancelToken,
                        progressListener = progressListener,
                    )

                    when (attemptResult) {
                        is MirrorDownloadOutcome.Downloaded -> {
                            val actualSha256 = try {
                                computeSha256Hex(stagingFile)
                            } catch (exc: IOException) {
                                attempts.add(HyRuntimeMirrorAttempt(candidate.mirror.id, "HASH_READ_ERROR"))
                                lastFailureDetail = exc.message ?: "Failed reading downloaded file"
                                continue
                            }

                            if (!constantTimeHexEquals(actualSha256, manifest.normalizedSha256)) {
                                // Mandatory rule: delete corrupt staging and checkpoint files immediately.
                                runCatching { Files.deleteIfExists(partFile.toPath()) }
                                val mismatch = HyRuntimeInstallResult.HashMismatch(
                                    expectedSha256 = manifest.normalizedSha256,
                                    actualSha256 = actualSha256,
                                    mirrorId = candidate.mirror.id,
                                )
                                lastHashMismatch = mismatch
                                attempts.add(HyRuntimeMirrorAttempt(candidate.mirror.id, "HASH_MISMATCH"))
                                lastFailureDetail = "SHA-256 mismatch from ${candidate.mirror.id}"
                                continue
                            }

                            committed = true
                            return@withLock commitVerifiedFile(
                                stagingFile = stagingFile,
                                partFile = partFile,
                                targetFile = targetFile,
                                manifest = manifest,
                                mirrorId = candidate.mirror.id,
                                resumed = attemptResult.resumedFromBytes > 0L,
                            )
                        }

                        is MirrorDownloadOutcome.Cancelled -> {
                            return@withLock HyRuntimeInstallResult.Cancelled(
                                partialBytes = attemptResult.partialBytes,
                            )
                        }

                        is MirrorDownloadOutcome.Failed -> {
                            attempts.add(HyRuntimeMirrorAttempt(candidate.mirror.id, attemptResult.code))
                            lastFailureDetail = attemptResult.detail
                        }
                    }
                } finally {
                    if (!committed) {
                        runCatching { Files.deleteIfExists(stagingFile.toPath()) }
                    }
                }
            }

            if (lastHashMismatch != null) {
                return@withLock lastHashMismatch
            }
            HyRuntimeInstallResult.Failed(
                reasonCode = "HYRUNTIME_ALL_MIRRORS_FAILED",
                detail = lastFailureDetail,
                attempts = attempts,
            )
        }
    }

    /**
     * Loads persisted non-secret metadata JSON from [installDir], or null if missing/invalid.
     */
    fun loadInstalledMetadata(): HyRuntimeInstalledMetadata? {
        val file = metadataFile()
        if (!file.isFile) return null
        return runCatching {
            decodeMetadataJson(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    /**
     * Returns true iff metadata matches [manifest], the image file exists with matching length,
     * and its streaming SHA-256 digest matches [manifest.normalizedSha256].
     */
    fun isImageReady(manifest: HyRuntimeManifest): Boolean {
        val metadata = loadInstalledMetadata() ?: return false
        if (metadata.version != manifest.version ||
            metadata.arch != manifest.arch ||
            metadata.relativePath != manifest.relativePath ||
            !constantTimeHexEquals(metadata.sha256Hex, manifest.normalizedSha256)
        ) {
            return false
        }
        return verifyInstalledFile(manifest)
    }

    /**
     * Verifies that the installed image file exists, matches expected size, and passes SHA-256.
     */
    fun verifyInstalledFile(manifest: HyRuntimeManifest): Boolean {
        val target = runCatching { resolveTargetFile(manifest) }.getOrNull() ?: return false
        if (!target.isFile || target.length() != manifest.compressedSizeBytes) return false
        val actual = runCatching { computeSha256Hex(target) }.getOrNull() ?: return false
        return constantTimeHexEquals(actual, manifest.normalizedSha256)
    }

    private fun seedStagingFromPartFile(
        partFile: File,
        stagingFile: File,
        expectedSizeBytes: Long,
    ) {
        if (!partFile.isFile) return
        when (computeResumePlan(partFile.length(), expectedSizeBytes)) {
            is HyRuntimeResumePlan.Resume -> {
                try {
                    Files.copy(
                        partFile.toPath(),
                        stagingFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: IOException) {
                    runCatching { Files.deleteIfExists(partFile.toPath()) }
                    runCatching { Files.write(stagingFile.toPath(), ByteArray(0)) }
                }
            }
            is HyRuntimeResumePlan.RestartOversized -> {
                runCatching { Files.deleteIfExists(partFile.toPath()) }
            }
            is HyRuntimeResumePlan.VerifyExisting,
            is HyRuntimeResumePlan.StartFresh,
            -> Unit
        }
    }

    private fun downloadFromMirror(
        candidate: HyRuntimeResolvedMirror,
        manifest: HyRuntimeManifest,
        stagingFile: File,
        partFile: File,
        cancelToken: HyRuntimeCancelToken,
        progressListener: HyRuntimeProgressListener?,
    ): MirrorDownloadOutcome {
        val initialPlan = computeResumePlan(
            partFileBytes = if (stagingFile.isFile) stagingFile.length() else 0L,
            expectedSizeBytes = manifest.compressedSizeBytes,
        )
        var resumeOffset = when (initialPlan) {
            is HyRuntimeResumePlan.StartFresh -> 0L
            is HyRuntimeResumePlan.Resume -> initialPlan.offsetBytes
            is HyRuntimeResumePlan.VerifyExisting -> return MirrorDownloadOutcome.Downloaded(
                resumedFromBytes = manifest.compressedSizeBytes,
            )
            is HyRuntimeResumePlan.RestartOversized -> {
                runCatching { Files.deleteIfExists(partFile.toPath()) }
                runCatching { Files.write(stagingFile.toPath(), ByteArray(0)) }
                0L
            }
        }

        var retriedAfter416 = false
        var currentUrl = candidate.url
        var redirects = 0

        while (true) {
            if (cancelToken.isCancelled()) {
                return MirrorDownloadOutcome.Cancelled(if (stagingFile.isFile) stagingFile.length() else 0L)
            }

            val response = try {
                transport.openGet(
                    url = currentUrl,
                    rangeStartBytes = resumeOffset,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                )
            } catch (exc: IOException) {
                return MirrorDownloadOutcome.Failed("IO_ERROR", exc.message ?: "Network error")
            } catch (exc: Exception) {
                return MirrorDownloadOutcome.Failed("TRANSPORT_ERROR", exc.message ?: "Transport error")
            }

            response.use { resp ->
                if (resp.statusCode in REDIRECT_CODES) {
                    val location = resp.location
                        ?: return MirrorDownloadOutcome.Failed("REDIRECT_NO_LOCATION", "HTTP ${resp.statusCode}")
                    if (++redirects > MAX_REDIRECTS) {
                        return MirrorDownloadOutcome.Failed("TOO_MANY_REDIRECTS", "Exceeded $MAX_REDIRECTS redirects")
                    }
                    val nextUri = try {
                        val resolved = URI(currentUrl).resolve(location)
                        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl(resolved.toString())
                    } catch (exc: Exception) {
                        return MirrorDownloadOutcome.Failed(
                            "INSECURE_REDIRECT",
                            exc.message ?: "Redirect blocked by HTTPS policy",
                        )
                    }
                    currentUrl = nextUri.toString()
                    return@use
                }

                if (resp.statusCode == HTTP_RANGE_NOT_SATISFIABLE) {
                    if (stagingFile.isFile && stagingFile.length() == manifest.compressedSizeBytes) {
                        return MirrorDownloadOutcome.Downloaded(resumedFromBytes = manifest.compressedSizeBytes)
                    }
                    if (!retriedAfter416) {
                        retriedAfter416 = true
                        runCatching { Files.deleteIfExists(partFile.toPath()) }
                        runCatching { Files.write(stagingFile.toPath(), ByteArray(0)) }
                        resumeOffset = 0L
                        return@use
                    }
                    return MirrorDownloadOutcome.Failed("HTTP_416", "Range not satisfiable")
                }

                val append: Boolean
                val startingBytes: Long
                when (resp.statusCode) {
                    HTTP_PARTIAL_CONTENT -> {
                        if (resumeOffset <= 0L) {
                            return MirrorDownloadOutcome.Failed("UNEXPECTED_206", "Received 206 without Range request")
                        }
                        val rangeStart = parseContentRangeStart(resp.contentRange)
                        if (rangeStart != null && rangeStart != resumeOffset) {
                            runCatching { Files.deleteIfExists(partFile.toPath()) }
                            return MirrorDownloadOutcome.Failed(
                                "CONTENT_RANGE_MISMATCH",
                                "Expected offset $resumeOffset, got $rangeStart",
                            )
                        }
                        append = true
                        startingBytes = resumeOffset
                    }

                    HTTP_OK -> {
                        // Server ignored Range header: overwrite private staging file from byte 0.
                        append = false
                        startingBytes = 0L
                    }

                    in 400..499 -> {
                        return MirrorDownloadOutcome.Failed("HTTP_${resp.statusCode}", "Deterministic HTTP ${resp.statusCode}")
                    }

                    else -> {
                        return MirrorDownloadOutcome.Failed("HTTP_${resp.statusCode}", "HTTP ${resp.statusCode}")
                    }
                }

                val body = resp.body
                    ?: return MirrorDownloadOutcome.Failed("EMPTY_BODY", "Response body was null")

                val streamOutcome = streamToFile(
                    input = body,
                    stagingFile = stagingFile,
                    partFile = partFile,
                    append = append,
                    startingBytes = startingBytes,
                    expectedSizeBytes = manifest.compressedSizeBytes,
                    mirrorId = candidate.mirror.id,
                    cancelToken = cancelToken,
                    progressListener = progressListener,
                )
                return streamOutcome
            }
        }
    }

    private fun streamToFile(
        input: InputStream,
        stagingFile: File,
        partFile: File,
        append: Boolean,
        startingBytes: Long,
        expectedSizeBytes: Long,
        mirrorId: String,
        cancelToken: HyRuntimeCancelToken,
        progressListener: HyRuntimeProgressListener?,
    ): MirrorDownloadOutcome {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var totalBytes = startingBytes
        var sizeExceeded = false
        try {
            FileOutputStream(stagingFile, append).use { out ->
                while (true) {
                    if (cancelToken.isCancelled()) {
                        out.flush()
                        return MirrorDownloadOutcome.Cancelled(partialBytes = totalBytes)
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val nextTotal = totalBytes + read
                    if (nextTotal > expectedSizeBytes) {
                        sizeExceeded = true
                        return@use
                    }
                    out.write(buffer, 0, read)
                    totalBytes = nextTotal
                    progressListener?.onProgress(
                        HyRuntimeProgress(
                            downloadedBytes = totalBytes,
                            totalBytes = expectedSizeBytes,
                            mirrorId = mirrorId,
                            resumedFromBytes = startingBytes,
                        ),
                    )
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
        } catch (exc: IOException) {
            return MirrorDownloadOutcome.Failed("STREAM_IO_ERROR", exc.message ?: "Stream read/write error")
        }

        if (sizeExceeded) {
            runCatching { Files.deleteIfExists(partFile.toPath()) }
            runCatching { Files.deleteIfExists(stagingFile.toPath()) }
            return MirrorDownloadOutcome.Failed(
                "SIZE_EXCEEDED",
                "Stream exceeded manifest size ($expectedSizeBytes bytes)",
            )
        }

        if (totalBytes != expectedSizeBytes) {
            return MirrorDownloadOutcome.Failed(
                "INCOMPLETE_DOWNLOAD",
                "Downloaded $totalBytes of $expectedSizeBytes bytes",
            )
        }
        return MirrorDownloadOutcome.Downloaded(resumedFromBytes = startingBytes)
    }

    private fun commitVerifiedFile(
        stagingFile: File,
        partFile: File,
        targetFile: File,
        manifest: HyRuntimeManifest,
        mirrorId: String,
        resumed: Boolean,
    ): HyRuntimeInstallResult {
        try {
            atomicMove(stagingFile, targetFile)
        } catch (exc: IOException) {
            runCatching { Files.deleteIfExists(stagingFile.toPath()) }
            return HyRuntimeInstallResult.Failed(
                reasonCode = "HYRUNTIME_COMMIT_FAILED",
                detail = exc.message ?: "Atomic rename failed",
                attempts = listOf(HyRuntimeMirrorAttempt(mirrorId, "COMMIT_FAILED")),
            )
        }
        runCatching { Files.deleteIfExists(partFile.toPath()) }

        val metadata = HyRuntimeInstalledMetadata(
            version = manifest.version,
            arch = manifest.arch,
            relativePath = manifest.relativePath,
            compressedSizeBytes = manifest.compressedSizeBytes,
            extractedSizeBytes = manifest.extractedSizeBytes,
            sha256Hex = manifest.normalizedSha256,
            installedAtEpochMs = clockMs(),
            mirrorId = mirrorId,
        )

        try {
            persistMetadata(metadata)
        } catch (exc: IOException) {
            return HyRuntimeInstallResult.Failed(
                reasonCode = "HYRUNTIME_METADATA_WRITE_FAILED",
                detail = exc.message ?: "Failed writing metadata JSON",
                attempts = listOf(HyRuntimeMirrorAttempt(mirrorId, "METADATA_WRITE_FAILED")),
            )
        }

        return HyRuntimeInstallResult.Success(
            imageFile = targetFile,
            metadata = metadata,
            resumed = resumed,
        )
    }

    private fun persistMetadata(metadata: HyRuntimeInstalledMetadata) {
        val target = metadataFile()
        val parentDir = target.parentFile ?: ensureInstallDir()
        withLock(
            key = target.canonicalPath,
            onInterrupted = { throw IOException("Interrupted while acquiring metadata lock") },
        ) {
            val tmp = createPrivateTempFile(parentDir, "${target.name}.", ".tmp")
            val json = encodeMetadataJson(metadata).toByteArray(Charsets.UTF_8)
            var committed = false
            try {
                FileOutputStream(tmp, false).use { out ->
                    out.write(json)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                atomicMove(tmp, target)
                committed = true
            } finally {
                if (!committed) {
                    runCatching { Files.deleteIfExists(tmp.toPath()) }
                }
            }
        }
    }

    private fun metadataFile(): File = File(ensureInstallDir(), METADATA_FILE_NAME)

    private fun ensureInstallDir(): File {
        if (!installDir.exists()) {
            installDir.mkdirs()
        }
        return installDir.canonicalFile
    }

    private sealed interface MirrorDownloadOutcome {
        data class Downloaded(val resumedFromBytes: Long) : MirrorDownloadOutcome
        data class Cancelled(val partialBytes: Long) : MirrorDownloadOutcome
        data class Failed(val code: String, val detail: String) : MirrorDownloadOutcome
    }

    companion object {
        const val METADATA_FILE_NAME: String = "hyruntime-metadata.json"
        const val PART_SUFFIX: String = ".part"
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 15_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 30_000
        const val MAX_REDIRECTS: Int = 5
        private const val STREAM_BUFFER_BYTES: Int = 32 * 1024

        private const val HTTP_OK: Int = 200
        private const val HTTP_PARTIAL_CONTENT: Int = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE: Int = 416
        private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
        private val pathLocks: MutableMap<String, RefCountedLock> = HashMap()

        private class RefCountedLock(
            val lock: ReentrantLock = ReentrantLock(),
            var refs: Int = 0,
        )

        private inline fun <T> withLock(
            key: String,
            onInterrupted: () -> T,
            block: () -> T,
        ): T {
            val holder = synchronized(pathLocks) {
                val entry = pathLocks.getOrPut(key) { RefCountedLock() }
                entry.refs++
                entry
            }
            val locked = try {
                holder.lock.lockInterruptibly()
                true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!locked) {
                decrementLockRef(key, holder)
                return onInterrupted()
            }
            return try {
                block()
            } finally {
                holder.lock.unlock()
                decrementLockRef(key, holder)
            }
        }

        private fun decrementLockRef(key: String, holder: RefCountedLock) {
            synchronized(pathLocks) {
                holder.refs--
                if (holder.refs == 0 && pathLocks[key] === holder) {
                    pathLocks.remove(key)
                }
            }
        }

        private fun createPrivateTempFile(dir: File, prefix: String, suffix: String = ".tmp"): File {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return Files.createTempFile(dir.toPath(), prefix, suffix).toFile()
        }

        /**
         * Pure function computing the resume action from existing `.part` file size.
         */
        fun computeResumePlan(partFileBytes: Long, expectedSizeBytes: Long): HyRuntimeResumePlan {
            require(expectedSizeBytes > 0L) { "expectedSizeBytes must be positive" }
            return when {
                partFileBytes <= 0L -> HyRuntimeResumePlan.StartFresh
                partFileBytes > expectedSizeBytes -> HyRuntimeResumePlan.RestartOversized(partFileBytes)
                partFileBytes == expectedSizeBytes -> HyRuntimeResumePlan.VerifyExisting
                else -> HyRuntimeResumePlan.Resume(partFileBytes)
            }
        }

        /**
         * Parses the starting byte offset from an HTTP `Content-Range` header (e.g. `bytes 100-199/200`).
         */
        fun parseContentRangeStart(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
            return match.groupValues[1].toLongOrNull()
        }

        /**
         * Streams [file] through SHA-256 and returns lowercase 64-char hex digest.
         */
        fun computeSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            return bytesToHexLower(digest.digest())
        }

        internal fun constantTimeHexEquals(a: String, b: String): Boolean {
            val left = a.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
            val right = b.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
            return MessageDigest.isEqual(left, right)
        }

        private fun bytesToHexLower(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(chars)
        }

        private fun atomicMove(source: File, target: File) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }

        internal fun encodeMetadataJson(metadata: HyRuntimeInstalledMetadata): String = buildString {
            append("{\n")
            append("  \"version\": \"").append(escapeJson(metadata.version)).append("\",\n")
            append("  \"arch\": \"").append(escapeJson(metadata.arch)).append("\",\n")
            append("  \"relativePath\": \"").append(escapeJson(metadata.relativePath)).append("\",\n")
            append("  \"compressedSizeBytes\": ").append(metadata.compressedSizeBytes).append(",\n")
            append("  \"extractedSizeBytes\": ").append(metadata.extractedSizeBytes).append(",\n")
            append("  \"sha256Hex\": \"").append(escapeJson(metadata.sha256Hex.lowercase(Locale.ROOT))).append("\",\n")
            append("  \"installedAtEpochMs\": ").append(metadata.installedAtEpochMs).append(",\n")
            append("  \"mirrorId\": \"").append(escapeJson(metadata.mirrorId)).append("\"\n")
            append("}\n")
        }

        internal fun decodeMetadataJson(raw: String): HyRuntimeInstalledMetadata {
            val map = parseFlatJsonObject(raw)
            return HyRuntimeInstalledMetadata(
                version = map.requireString("version"),
                arch = map.requireString("arch"),
                relativePath = map.requireString("relativePath"),
                compressedSizeBytes = map.requireLong("compressedSizeBytes"),
                extractedSizeBytes = map.requireLong("extractedSizeBytes"),
                sha256Hex = map.requireString("sha256Hex").lowercase(Locale.ROOT),
                installedAtEpochMs = map.requireLong("installedAtEpochMs"),
                mirrorId = map.requireString("mirrorId"),
            )
        }

        private fun escapeJson(value: String): String = buildString(value.length + 4) {
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch < ' ') {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }

        private fun parseFlatJsonObject(raw: String): Map<String, Any> {
            val parser = FlatJsonParser(raw)
            return parser.parseObject()
        }

        private fun Map<String, Any>.requireString(key: String): String =
            (this[key] as? String) ?: throw IllegalArgumentException("Missing string field '$key'")

        private fun Map<String, Any>.requireLong(key: String): Long =
            (this[key] as? Long) ?: throw IllegalArgumentException("Missing long field '$key'")
    }
}

private class FlatJsonParser(private val input: String) {
    private var idx = 0

    fun parseObject(): Map<String, Any> {
        val result = LinkedHashMap<String, Any>()
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            idx++
            skipWhitespace()
            ensureEof()
            return result
        }
        while (true) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            val value: Any = when (peek()) {
                '"' -> parseString()
                '-', in '0'..'9' -> parseLong()
                else -> throw IllegalArgumentException("Unsupported JSON value at index $idx")
            }
            result[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> idx++
                '}' -> {
                    idx++
                    skipWhitespace()
                    ensureEof()
                    return result
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' at index $idx")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val out = StringBuilder()
        while (idx < input.length) {
            val ch = input[idx++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    if (idx >= input.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = input[idx++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (idx + 4 > input.length) throw IllegalArgumentException("Truncated unicode escape")
                            val hex = input.substring(idx, idx + 4)
                            out.append(hex.toInt(16).toChar())
                            idx += 4
                        }
                        else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                    }
                }
                else -> out.append(ch)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun parseLong(): Long {
        val start = idx
        if (peek() == '-') idx++
        while (idx < input.length && input[idx] in '0'..'9') {
            idx++
        }
        return input.substring(start, idx).toLong()
    }

    private fun skipWhitespace() {
        while (idx < input.length && input[idx].isWhitespace()) {
            idx++
        }
    }

    private fun peek(): Char =
        if (idx < input.length) input[idx] else '\u0000'

    private fun expect(ch: Char) {
        if (idx >= input.length || input[idx] != ch) {
            throw IllegalArgumentException("Expected '$ch' at index $idx")
        }
        idx++
    }

    private fun ensureEof() {
        if (idx != input.length) {
            throw IllegalArgumentException("Unexpected trailing JSON content at index $idx")
        }
    }
}
