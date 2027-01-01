package com.huayu.agent.platform.exec

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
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
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream

/**
 * Structured error codes for [HyNpmInstallException].
 */
enum class HyNpmErrorCode {
    INVALID_PACKAGE_NAME,
    INVALID_VERSION,
    INSECURE_URL,
    METADATA_FETCH_FAILED,
    INVALID_METADATA,
    TARBALL_DOWNLOAD_FAILED,
    SIZE_LIMIT_EXCEEDED,
    INTEGRITY_MISMATCH,
    ARCHIVE_SECURITY_VIOLATION,
    ARCHIVE_CORRUPT,
    INVALID_PACKAGE_JSON,
    ENTRY_NOT_FOUND,
    INSTALL_IO_ERROR,
    CANCELLED,
}

/**
 * Structured, redacted exception raised when [HyNpmRegistryInstaller] cannot complete an installation.
 */
class HyNpmInstallException(
    val code: HyNpmErrorCode,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Result returned by [HyNpmRegistryInstaller.install] after integrity verification, safe extraction,
 * atomic directory replacement, `package.json` `bin` resolution, and metadata persistence succeed.
 */
data class HyNpmInstallResult(
    val packageName: String,
    val version: String,
    val installDir: File,
    val entryJsPath: File,
    val sha512OrShasum: String,
) {
    /**
     * POSIX-style relative path of [entryJsPath] inside [installDir] (e.g. `bin/codex.js`).
     */
    val entryJsRelativePath: String
        get() = entryJsPath.relativeTo(installDir).invariantSeparatorsPath
}

/**
 * Non-secret installation metadata persisted as JSON after installation succeeds.
 * Never stores tokens, API keys, credentials, HTTP headers, or query parameters.
 */
data class HyNpmInstalledMetadata(
    val packageName: String,
    val version: String,
    val installDirRelativePath: String,
    val entryJsRelativePath: String,
    val sha512OrShasum: String,
    val registryOrigin: String,
    val installedAtEpochMs: Long,
) {
    init {
        HyNpmRegistryInstaller.validatePackageName(packageName)
        HyNpmRegistryInstaller.validateVersionSpec(version)
        HyNpmRegistryInstaller.validateRelativePath(installDirRelativePath, "installDirRelativePath")
        HyNpmRegistryInstaller.validateRelativePath(entryJsRelativePath, "entryJsRelativePath")
        require(sha512OrShasum.isNotBlank() && !sha512OrShasum.contains('\u0000')) {
            "sha512OrShasum must not be blank"
        }
        require(registryOrigin.isNotBlank() && !registryOrigin.contains('?') && !registryOrigin.contains('@')) {
            "registryOrigin must be a clean non-secret origin"
        }
        require(installedAtEpochMs >= 0L) { "installedAtEpochMs must be non-negative" }
    }
}

/**
 * Pure Kotlin HTTPS npm registry tarball installer.
 *
 * Security and compliance invariants:
 * - Zero `curl`, zero `sh`, zero `npm` binary, zero external dependencies (pure JDK + Kotlin stdlib).
 * - Strict HTTPS-only registry and tarball URLs by default; loopback HTTP (`127.0.0.1`/`localhost`/`::1`)
 *   is allowed only when explicitly enabled via [allowLoopbackHttp] for unit tests.
 * - Ordered registry mirror fallback with manual redirect validation (blocks HTTPS -> HTTP downgrade,
 *   embedded credentials, and path traversal).
 * - Strict tarball byte budget ([maxTarballBytes]), streaming SHA-512 SRI (or SHA-1 `shasum` fallback)
 *   verification in constant time, and guaranteed staging file cleanup on mismatch/error/cancellation.
 * - Hardened pure-Kotlin POSIX ustar tar + GZIP extractor that strips leading `package/`, rejects
 *   absolute paths, `..`, NUL bytes, escaping symlinks/hardlinks, unsupported device nodes, and
 *   entry count / extracted size overflow.
 * - Atomic staging -> final directory swap with rollback on failure.
 * - Non-secret JSON metadata persistence (zero tokens, passwords, or keys).
 */
class HyNpmRegistryInstaller(
    private val installRootDir: File,
    private val registries: List<String> = DEFAULT_REGISTRIES,
    private val allowLoopbackHttp: Boolean = false,
    private val maxTarballBytes: Long = DEFAULT_MAX_TARBALL_BYTES,
    private val maxExtractedBytes: Long = DEFAULT_MAX_EXTRACTED_BYTES,
    private val maxEntryCount: Int = DEFAULT_MAX_ENTRY_COUNT,
    private val maxMetadataBytes: Long = DEFAULT_MAX_METADATA_BYTES,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val validatedRegistries: List<URI>

    init {
        require(registries.isNotEmpty()) { "At least one npm registry URL is required" }
        require(maxTarballBytes > 0L) { "maxTarballBytes must be positive" }
        require(maxExtractedBytes > 0L) { "maxExtractedBytes must be positive" }
        require(maxEntryCount > 0) { "maxEntryCount must be positive" }
        require(maxMetadataBytes > 0L) { "maxMetadataBytes must be positive" }
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
        validatedRegistries = registries.map { raw ->
            validateUrl(raw, allowLoopbackHttp = allowLoopbackHttp, allowQuery = false)
        }
    }

    /**
     * Installs [packageName] at [versionOrLatest] (default `"latest"`) from the configured ordered
     * registries, verifies integrity, extracts safely, resolves `package.json` `"bin"` (optionally
     * selecting [binName]), atomically commits the install directory, and persists non-secret metadata.
     */
    fun install(
        packageName: String,
        versionOrLatest: String = "latest",
        binName: String? = null,
        isCancelled: () -> Boolean = { false },
    ): HyNpmInstallResult {
        val validPkg = try {
            validatePackageName(packageName)
        } catch (exc: IllegalArgumentException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_PACKAGE_NAME,
                sanitizeError(exc.message ?: "Invalid npm package name"),
                exc,
            )
        }
        val validVersionSpec = try {
            validateVersionSpec(versionOrLatest)
        } catch (exc: IllegalArgumentException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_VERSION,
                sanitizeError(exc.message ?: "Invalid npm version spec"),
                exc,
            )
        }
        if (binName != null && (binName.isBlank() || binName.contains('\u0000'))) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ENTRY_NOT_FOUND,
                "Requested binName must not be blank or contain NUL bytes",
            )
        }
        checkNotCancelled(isCancelled)

        val finalInstallDir = resolveInstallDir(validPkg)
        val lockKey = finalInstallDir.canonicalPath
        return withLock(lockKey) {
            checkNotCancelled(isCancelled)
            installLocked(
                packageName = validPkg,
                versionOrLatest = validVersionSpec,
                binName = binName,
                finalInstallDir = finalInstallDir,
                isCancelled = isCancelled,
            )
        }
    }

    /**
     * Resolves the canonical final installation directory for [packageName] strictly inside [installRootDir].
     */
    fun resolveInstallDir(packageName: String): File {
        val validPkg = validatePackageName(packageName)
        val root = ensureRootDir()
        val relPath = packageDirRelativePath(validPkg)
        val candidate = File(root, relPath).canonicalFile
        ensureStrictChild(root, candidate, "Install directory escapes installRootDir")
        return candidate
    }

    /**
     * Loads persisted non-secret installation metadata for [packageName], or `null` if absent or unreadable.
     */
    fun loadInstalledMetadata(packageName: String): HyNpmInstalledMetadata? {
        val file = runCatching { metadataFileFor(packageName) }.getOrNull() ?: return null
        if (!file.isFile) return null
        return runCatching {
            decodeMetadataJson(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    /**
     * Returns the metadata JSON file path for [packageName] strictly inside [installRootDir].
     */
    fun metadataFileFor(packageName: String): File {
        val validPkg = validatePackageName(packageName)
        val root = ensureRootDir()
        val relPath = metadataRelativePath(validPkg)
        val candidate = File(root, relPath).canonicalFile
        ensureStrictChild(root, candidate, "Metadata path escapes installRootDir")
        return candidate
    }

    private fun installLocked(
        packageName: String,
        versionOrLatest: String,
        binName: String?,
        finalInstallDir: File,
        isCancelled: () -> Boolean,
    ): HyNpmInstallResult {
        val failureReasons = ArrayList<String>(validatedRegistries.size)
        var terminalException: HyNpmInstallException? = null

        for (registryUri in validatedRegistries) {
            checkNotCancelled(isCancelled)
            val registryOrigin = extractCleanOrigin(registryUri)
            try {
                return installFromSingleRegistry(
                    registryUri = registryUri,
                    registryOrigin = registryOrigin,
                    packageName = packageName,
                    versionOrLatest = versionOrLatest,
                    binName = binName,
                    finalInstallDir = finalInstallDir,
                    isCancelled = isCancelled,
                )
            } catch (exc: HyNpmInstallException) {
                if (exc.code == HyNpmErrorCode.CANCELLED ||
                    exc.code == HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION ||
                    exc.code == HyNpmErrorCode.INVALID_PACKAGE_JSON ||
                    exc.code == HyNpmErrorCode.ENTRY_NOT_FOUND ||
                    exc.code == HyNpmErrorCode.INSECURE_URL
                ) {
                    throw exc
                }
                if (exc.code == HyNpmErrorCode.INTEGRITY_MISMATCH ||
                    exc.code == HyNpmErrorCode.SIZE_LIMIT_EXCEEDED
                ) {
                    terminalException = exc
                }
                failureReasons.add("$registryOrigin: ${exc.code.name} (${sanitizeError(exc.message.orEmpty(), 160)})")
            }
        }

        if (terminalException != null) {
            throw terminalException
        }
        val summary = failureReasons.joinToString("; ")
        throw HyNpmInstallException(
            HyNpmErrorCode.METADATA_FETCH_FAILED,
            sanitizeError("All configured npm registries failed for '$packageName@$versionOrLatest': $summary"),
        )
    }

    private fun installFromSingleRegistry(
        registryUri: URI,
        registryOrigin: String,
        packageName: String,
        versionOrLatest: String,
        binName: String?,
        finalInstallDir: File,
        isCancelled: () -> Boolean,
    ): HyNpmInstallResult {
        val pkgMeta = fetchPackageMetadata(
            registryUri = registryUri,
            packageName = packageName,
            versionOrLatest = versionOrLatest,
            isCancelled = isCancelled,
        )

        val packagesParent = finalInstallDir.parentFile ?: ensureRootDir()
        if (!packagesParent.exists() && !packagesParent.mkdirs()) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                "Unable to create package parent directory",
            )
        }

        val tempTgzFile = try {
            Files.createTempFile(packagesParent.toPath(), ".hy-npm-dl-", ".tgz.tmp").toFile()
        } catch (exc: IOException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                sanitizeError("Unable to create tarball staging file: ${exc.message}"),
                exc,
            )
        }

        var stagingDir: Path? = null
        var committed = false
        try {
            val verifiedIntegrity = downloadAndVerifyTarball(
                tarballUrl = pkgMeta.tarballUrl,
                expectedIntegrity = pkgMeta.expectedIntegrity,
                targetFile = tempTgzFile,
                isCancelled = isCancelled,
            )

            checkNotCancelled(isCancelled)
            stagingDir = Files.createTempDirectory(packagesParent.toPath(), ".hy-npm-stage-")
            extractTarGzSafely(
                tgzFile = tempTgzFile,
                stagingRoot = stagingDir,
                isCancelled = isCancelled,
            )

            checkNotCancelled(isCancelled)
            val entryRelativePath = resolveBinEntryRelativePath(
                stagingRoot = stagingDir,
                packageName = packageName,
                binName = binName,
            )

            checkNotCancelled(isCancelled)
            replaceDirectoryAtomically(
                stagingDir = stagingDir,
                targetDir = finalInstallDir.toPath(),
            )
            committed = true

            val finalEntryJs = File(finalInstallDir, entryRelativePath).canonicalFile
            ensureStrictChild(finalInstallDir, finalEntryJs, "Resolved JS entry escapes installDir")
            if (!Files.isRegularFile(finalEntryJs.toPath(), NOFOLLOW_LINKS)) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ENTRY_NOT_FOUND,
                    "Resolved JS entry does not exist after commit: $entryRelativePath",
                )
            }

            val metadata = HyNpmInstalledMetadata(
                packageName = packageName,
                version = pkgMeta.version,
                installDirRelativePath = packageDirRelativePath(packageName),
                entryJsRelativePath = entryRelativePath,
                sha512OrShasum = verifiedIntegrity,
                registryOrigin = registryOrigin,
                installedAtEpochMs = clockMs(),
            )
            persistMetadata(packageName, metadata)

            return HyNpmInstallResult(
                packageName = packageName,
                version = pkgMeta.version,
                installDir = finalInstallDir,
                entryJsPath = finalEntryJs,
                sha512OrShasum = verifiedIntegrity,
            )
        } finally {
            runCatching { Files.deleteIfExists(tempTgzFile.toPath()) }
            if (!committed && stagingDir != null) {
                runCatching { deleteTree(stagingDir) }
            }
        }
    }

    private fun fetchPackageMetadata(
        registryUri: URI,
        packageName: String,
        versionOrLatest: String,
        isCancelled: () -> Boolean,
    ): RegistryVersionMetadata {
        val base = registryUri.toString().trimEnd('/')
        val encodedPkg = encodePackageName(packageName)
        val encodedVersion = encodePathSegment(versionOrLatest)
        val primaryUrl = "$base/$encodedPkg/$encodedVersion"

        val response = fetchMetadataUrl(primaryUrl, isCancelled)
        val jsonText = when {
            response.statusCode == HTTP_OK -> response.bodyText
            // Some registries (e.g. npmjs.org) return 404/405 for /@scope%2Fname/<version>
            // and expect either /@scope/name/<version> or the full packument /@scope%2Fname.
            packageName.startsWith("@") && (response.statusCode == 404 || response.statusCode == 405) -> {
                val unencodedScopeUrl = "$base/$packageName/$encodedVersion"
                val second = fetchMetadataUrl(unencodedScopeUrl, isCancelled)
                if (second.statusCode == HTTP_OK) {
                    second.bodyText
                } else if (second.statusCode == 404 || second.statusCode == 405) {
                    val packumentUrl = "$base/$encodedPkg"
                    val packument = fetchMetadataUrl(packumentUrl, isCancelled)
                    if (packument.statusCode == HTTP_OK) {
                        return parsePackumentVersionMetadata(
                            rawJson = packument.bodyText,
                            versionOrLatest = versionOrLatest,
                        )
                    }
                    throw HyNpmInstallException(
                        HyNpmErrorCode.METADATA_FETCH_FAILED,
                        "Registry returned HTTP ${packument.statusCode} for package metadata",
                    )
                } else {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.METADATA_FETCH_FAILED,
                        "Registry returned HTTP ${second.statusCode} for package metadata",
                    )
                }
            }
            else -> throw HyNpmInstallException(
                HyNpmErrorCode.METADATA_FETCH_FAILED,
                "Registry returned HTTP ${response.statusCode} for package metadata",
            )
        }

        val rootObj = parseJsonObject(jsonText, HyNpmErrorCode.INVALID_METADATA)
        return extractVersionMetadata(rootObj)
    }

    private fun parsePackumentVersionMetadata(
        rawJson: String,
        versionOrLatest: String,
    ): RegistryVersionMetadata {
        val rootObj = parseJsonObject(rawJson, HyNpmErrorCode.INVALID_METADATA)
        val distTags = rootObj.objOrNull("dist-tags")
        val resolvedVersion = distTags?.stringOrNull(versionOrLatest) ?: versionOrLatest
        val versions = rootObj.objOrNull("versions")
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                "Registry packument missing 'versions' object",
            )
        val versionObj = versions.objOrNull(resolvedVersion)
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                "Registry packument missing version '$resolvedVersion'",
            )
        return extractVersionMetadata(versionObj)
    }

    private fun extractVersionMetadata(versionObj: JsonNode.JsonObject): RegistryVersionMetadata {
        val version = versionObj.stringOrNull("version")?.trim()
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                "Registry metadata missing 'version' string",
            )
        try {
            validateVersionSpec(version)
        } catch (exc: IllegalArgumentException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                sanitizeError("Registry returned invalid version string: ${exc.message}"),
                exc,
            )
        }

        val distObj = versionObj.objOrNull("dist")
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                "Registry metadata missing 'dist' object",
            )
        val tarballRaw = distObj.stringOrNull("tarball")?.trim()
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_METADATA,
                "Registry metadata missing 'dist.tarball' URL",
            )
        val tarballUri = try {
            validateUrl(tarballRaw, allowLoopbackHttp = allowLoopbackHttp, allowQuery = true)
        } catch (exc: IllegalArgumentException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSECURE_URL,
                sanitizeError("Invalid tarball URL in registry metadata: ${exc.message}"),
                exc,
            )
        }

        val integrityStr = distObj.stringOrNull("integrity")?.trim()
        val shasumStr = distObj.stringOrNull("shasum")?.trim()
        val expectedIntegrity = parseExpectedIntegrity(integrityStr, shasumStr)

        return RegistryVersionMetadata(
            version = version,
            tarballUrl = tarballUri.toString(),
            expectedIntegrity = expectedIntegrity,
        )
    }

    private fun parseExpectedIntegrity(
        integrity: String?,
        shasum: String?,
    ): ExpectedIntegrity {
        if (!integrity.isNullOrBlank()) {
            val tokens = integrity.split(Regex("\\s+"))
            for (token in tokens) {
                if (token.startsWith("sha512-")) {
                    val b64 = token.removePrefix("sha512-")
                    val decoded = try {
                        Base64.getDecoder().decode(b64)
                    } catch (exc: IllegalArgumentException) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.INVALID_METADATA,
                            "Malformed base64 in dist.integrity sha512",
                            exc,
                        )
                    }
                    if (decoded.size != SHA512_BYTES) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.INVALID_METADATA,
                            "Invalid SHA-512 digest length in dist.integrity (${decoded.size} bytes)",
                        )
                    }
                    val canonical = "sha512-${Base64.getEncoder().encodeToString(decoded)}"
                    return ExpectedIntegrity(
                        algorithm = "SHA-512",
                        expectedBytes = decoded,
                        canonicalString = canonical,
                    )
                }
            }
        }

        if (!shasum.isNullOrBlank()) {
            if (!SHA1_HEX_REGEX.matches(shasum)) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.INVALID_METADATA,
                    "Invalid SHA-1 hex format in dist.shasum",
                )
            }
            val lower = shasum.lowercase(Locale.ROOT)
            return ExpectedIntegrity(
                algorithm = "SHA-1",
                expectedBytes = hexToBytes(lower),
                canonicalString = lower,
            )
        }

        throw HyNpmInstallException(
            HyNpmErrorCode.INVALID_METADATA,
            "Registry metadata must include a valid dist.integrity (sha512) or dist.shasum (sha1)",
        )
    }

    private fun fetchMetadataUrl(
        url: String,
        isCancelled: () -> Boolean,
    ): MetadataHttpResult {
        return openGetWithRedirects(
            initialUrl = url,
            acceptHeader = "application/json",
            isCancelled = isCancelled,
        ).use { resp ->
            if (resp.statusCode != HTTP_OK) {
                return@use MetadataHttpResult(resp.statusCode, "")
            }
            if (resp.contentLength > maxMetadataBytes) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                    "Metadata response Content-Length (${resp.contentLength}) exceeds limit ($maxMetadataBytes bytes)",
                )
            }
            val input = resp.body ?: throw HyNpmInstallException(
                HyNpmErrorCode.METADATA_FETCH_FAILED,
                "Metadata response body was empty",
            )
            val bytes = readBoundedBytes(
                input = input,
                maxBytes = maxMetadataBytes,
                isCancelled = isCancelled,
                limitLabel = "Metadata response",
            )
            MetadataHttpResult(resp.statusCode, String(bytes, Charsets.UTF_8))
        }
    }

    private fun downloadAndVerifyTarball(
        tarballUrl: String,
        expectedIntegrity: ExpectedIntegrity,
        targetFile: File,
        isCancelled: () -> Boolean,
    ): String {
        val digest = MessageDigest.getInstance(expectedIntegrity.algorithm)

        openGetWithRedirects(
            initialUrl = tarballUrl,
            acceptHeader = "application/octet-stream",
            isCancelled = isCancelled,
        ).use { resp ->
            if (resp.statusCode != HTTP_OK) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.TARBALL_DOWNLOAD_FAILED,
                    "Tarball download failed with HTTP ${resp.statusCode}",
                )
            }
            if (resp.contentLength > maxTarballBytes) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                    "Tarball Content-Length (${resp.contentLength}) exceeds budget ($maxTarballBytes bytes)",
                )
            }
            val input = resp.body ?: throw HyNpmInstallException(
                HyNpmErrorCode.TARBALL_DOWNLOAD_FAILED,
                "Tarball response body was null",
            )

            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var totalBytes = 0L
            try {
                FileOutputStream(targetFile, false).use { out ->
                    while (true) {
                        checkNotCancelled(isCancelled)
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        val nextTotal = totalBytes + read
                        if (nextTotal > maxTarballBytes) {
                            throw HyNpmInstallException(
                                HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                                "Tarball download exceeded maximum budget ($maxTarballBytes bytes)",
                            )
                        }
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalBytes = nextTotal
                    }
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            } catch (exc: HyNpmInstallException) {
                runCatching { Files.deleteIfExists(targetFile.toPath()) }
                throw exc
            } catch (exc: IOException) {
                runCatching { Files.deleteIfExists(targetFile.toPath()) }
                throw HyNpmInstallException(
                    HyNpmErrorCode.TARBALL_DOWNLOAD_FAILED,
                    sanitizeError("I/O error while streaming tarball: ${exc.message}"),
                    exc,
                )
            }
        }

        val actualDigest = digest.digest()
        if (!MessageDigest.isEqual(actualDigest, expectedIntegrity.expectedBytes)) {
            runCatching { Files.deleteIfExists(targetFile.toPath()) }
            throw HyNpmInstallException(
                HyNpmErrorCode.INTEGRITY_MISMATCH,
                "Tarball ${expectedIntegrity.algorithm} integrity verification failed",
            )
        }
        return expectedIntegrity.canonicalString
    }

    private fun openGetWithRedirects(
        initialUrl: String,
        acceptHeader: String,
        isCancelled: () -> Boolean,
    ): HttpGetResponse {
        val initialUri = try {
            validateUrl(initialUrl, allowLoopbackHttp = allowLoopbackHttp, allowQuery = true)
        } catch (exc: IllegalArgumentException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSECURE_URL,
                sanitizeError(exc.message ?: "URL blocked by security policy"),
                exc,
            )
        }

        val initialScheme = initialUri.scheme.lowercase(Locale.ROOT)
        var currentUrl = initialUri.toString()
        var redirects = 0

        while (true) {
            checkNotCancelled(isCancelled)
            val connection = try {
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    useCaches = false
                    setRequestProperty("Accept", acceptHeader)
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", USER_AGENT)
                }
            } catch (exc: IOException) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.METADATA_FETCH_FAILED,
                    sanitizeError("Unable to open HTTP connection: ${exc.message}"),
                    exc,
                )
            }

            val statusCode = try {
                connection.responseCode
            } catch (exc: IOException) {
                runCatching { connection.disconnect() }
                throw HyNpmInstallException(
                    HyNpmErrorCode.METADATA_FETCH_FAILED,
                    sanitizeError("Network error while connecting: ${exc.message}"),
                    exc,
                )
            }

            if (statusCode in REDIRECT_CODES) {
                val location = connection.getHeaderField("Location")
                runCatching { connection.disconnect() }
                if (location.isNullOrBlank()) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.METADATA_FETCH_FAILED,
                        "Redirect HTTP $statusCode missing Location header",
                    )
                }
                if (++redirects > MAX_REDIRECTS) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.METADATA_FETCH_FAILED,
                        "Exceeded maximum redirect limit ($MAX_REDIRECTS)",
                    )
                }
                val resolvedUri = try {
                    val resolved = URI(currentUrl).resolve(location)
                    validateUrl(resolved.toString(), allowLoopbackHttp = allowLoopbackHttp, allowQuery = true)
                } catch (exc: Exception) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.INSECURE_URL,
                        sanitizeError("Redirect blocked by security policy: ${exc.message}"),
                        exc,
                    )
                }
                if (initialScheme == "https" && resolvedUri.scheme.lowercase(Locale.ROOT) != "https") {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.INSECURE_URL,
                        "Blocked HTTPS to HTTP redirect downgrade",
                    )
                }
                currentUrl = resolvedUri.toString()
                continue
            }

            val body = if (statusCode in 200..299) {
                try {
                    connection.inputStream
                } catch (exc: IOException) {
                    runCatching { connection.disconnect() }
                    throw HyNpmInstallException(
                        HyNpmErrorCode.METADATA_FETCH_FAILED,
                        sanitizeError("Failed reading response stream: ${exc.message}"),
                        exc,
                    )
                }
            } else {
                runCatching { connection.errorStream?.close() }
                null
            }

            return HttpGetResponse(
                statusCode = statusCode,
                contentLength = connection.contentLengthLong,
                body = body,
                closer = { connection.disconnect() },
            )
        }
    }

    private fun readBoundedBytes(
        input: InputStream,
        maxBytes: Long,
        isCancelled: () -> Boolean,
        limitLabel: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            checkNotCancelled(isCancelled)
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                    "$limitLabel exceeded maximum size ($maxBytes bytes)",
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Pure-Kotlin hardened POSIX ustar tar + GZIP extractor.
     * Strips leading `package/` prefix, enforces strict path/link containment, entry count,
     * and extracted byte budgets, and defers symlink creation until after all files are written.
     */
    private fun extractTarGzSafely(
        tgzFile: File,
        stagingRoot: Path,
        isCancelled: () -> Boolean,
    ) {
        val normalizedStage = stagingRoot.toAbsolutePath().normalize()
        val header = ByteArray(TAR_BLOCK_SIZE)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        val deferredSymlinks = ArrayList<Pair<Path, Path>>()

        var entryCount = 0
        var extractedFiles = 0
        var remainingBytes = maxExtractedBytes

        var pendingPaxPath: String? = null
        var pendingPaxLinkPath: String? = null
        var pendingPaxSize: Long? = null
        var pendingGnuLongName: String? = null
        var pendingGnuLongLink: String? = null

        try {
            DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(tgzFile)))).use { input ->
                while (true) {
                    checkNotCancelled(isCancelled)
                    val firstRead = readBlockOrEof(input, header)
                    if (!firstRead) {
                        break
                    }
                    if (isZeroBlock(header)) {
                        // Consume optional second zero EOF block and bounded trailing zero padding
                        // so GZIPInputStream verifies CRC32/ISIZE trailer.
                        val hasSecond = readBlockOrEof(input, header)
                        if (hasSecond && !isZeroBlock(header)) {
                            throw HyNpmInstallException(
                                HyNpmErrorCode.ARCHIVE_CORRUPT,
                                "Non-zero block encountered after tar EOF marker",
                            )
                        }
                        var padding = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            if (b != 0 || ++padding > MAX_TAR_TRAILING_PADDING) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                                    "Unexpected trailing data in tar archive",
                                )
                            }
                        }
                        break
                    }

                    verifyTarChecksum(header)

                    val rawTypeFlag = header[156].toInt().toChar()
                    val headerSize = parseTarOctalLong(readTarHeaderField(header, 124, 12), "size")
                    val headerMode = parseTarOctalLong(readTarHeaderField(header, 100, 8), "mode")

                    // Handle PAX extended headers and GNU long name/link headers.
                    when (rawTypeFlag) {
                        'x' -> {
                            val paxPayload = readBoundedTarPayload(input, headerSize, MAX_PAX_HEADER_BYTES, "PAX header")
                            val paxRecords = parsePaxRecords(paxPayload)
                            pendingPaxPath = paxRecords["path"]
                            pendingPaxLinkPath = paxRecords["linkpath"]
                            pendingPaxSize = paxRecords["size"]?.toLongOrNull()
                            continue
                        }
                        'g' -> {
                            readBoundedTarPayload(input, headerSize, MAX_PAX_HEADER_BYTES, "PAX global header")
                            continue
                        }
                        'L' -> {
                            val longBytes = readBoundedTarPayload(input, headerSize, MAX_LONG_NAME_BYTES, "GNU long name")
                            pendingGnuLongName = decodeGnuLongString(longBytes, "GNU long name")
                            continue
                        }
                        'K' -> {
                            val longBytes = readBoundedTarPayload(input, headerSize, MAX_LONG_NAME_BYTES, "GNU long link")
                            pendingGnuLongLink = decodeGnuLongString(longBytes, "GNU long link")
                            continue
                        }
                    }

                    val headerName = readTarHeaderField(header, 0, 100)
                    val headerPrefix = readTarHeaderField(header, 345, 155)
                    val headerLink = readTarHeaderField(header, 157, 100)

                    val effectiveRawPath = pendingPaxPath
                        ?: pendingGnuLongName
                        ?: if (headerPrefix.isEmpty()) headerName else "$headerPrefix/$headerName"
                    val effectiveLink = pendingPaxLinkPath ?: pendingGnuLongLink ?: headerLink
                    val effectiveSize = pendingPaxSize ?: headerSize

                    pendingPaxPath = null
                    pendingPaxLinkPath = null
                    pendingPaxSize = null
                    pendingGnuLongName = null
                    pendingGnuLongLink = null

                    if (++entryCount > maxEntryCount) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                            "Tarball entry count exceeded maximum limit ($maxEntryCount)",
                        )
                    }

                    if (effectiveSize < 0L || effectiveSize > remainingBytes) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                            "Tarball extracted size exceeded budget ($maxExtractedBytes bytes)",
                        )
                    }

                    val normalizedRelPath = sanitizeTarEntryPath(effectiveRawPath, rawTypeFlag == '5')
                    if (normalizedRelPath == null) {
                        // Top-level "package/" or "." directory entry itself.
                        if (rawTypeFlag != '5' || effectiveSize != 0L) {
                            throw HyNpmInstallException(
                                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                "Invalid top-level non-directory tar entry",
                            )
                        }
                        continue
                    }

                    val targetPath = normalizedStage.resolve(normalizedRelPath).normalize()
                    if (!targetPath.startsWith(normalizedStage) || targetPath == normalizedStage) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                            "Tar entry path escapes staging directory: $normalizedRelPath",
                        )
                    }

                    when (rawTypeFlag) {
                        '5' -> {
                            if (effectiveSize != 0L) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                                    "Directory tar entry must have zero size",
                                )
                            }
                            ensureNoSymlinkAncestors(normalizedStage, targetPath)
                            Files.createDirectories(targetPath)
                        }

                        '0', '\u0000' -> {
                            ensureNoSymlinkAncestors(normalizedStage, targetPath.parent)
                            Files.createDirectories(targetPath.parent)
                            if (Files.exists(targetPath, NOFOLLOW_LINKS)) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Duplicate or conflicting tar entry: $normalizedRelPath",
                                )
                            }
                            remainingBytes -= effectiveSize
                            Files.newOutputStream(targetPath, CREATE_NEW).use { out ->
                                var left = effectiveSize
                                while (left > 0L) {
                                    checkNotCancelled(isCancelled)
                                    val chunk = minOf(left, buffer.size.toLong()).toInt()
                                    input.readFully(buffer, 0, chunk)
                                    out.write(buffer, 0, chunk)
                                    left -= chunk
                                }
                            }
                            if ((headerMode and 0x49L) != 0L) {
                                runCatching { targetPath.toFile().setExecutable(true) }
                            }
                            skipTarPadding(input, effectiveSize, buffer)
                            extractedFiles++
                        }

                        '2' -> {
                            if (effectiveSize != 0L) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                                    "Symlink tar entry must have zero size",
                                )
                            }
                            validateTarLinkRaw(effectiveLink, "symlink")
                            if (effectiveLink.startsWith('/')) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Absolute symlink target rejected",
                                )
                            }
                            val resolvedLinkTarget = targetPath.parent.resolve(effectiveLink).normalize()
                            if (!resolvedLinkTarget.startsWith(normalizedStage) || resolvedLinkTarget == normalizedStage) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Symlink target escapes staging directory",
                                )
                            }
                            ensureNoSymlinkAncestors(normalizedStage, targetPath.parent)
                            Files.createDirectories(targetPath.parent)
                            val relativeTarget = targetPath.parent.relativize(resolvedLinkTarget)
                            deferredSymlinks.add(targetPath to relativeTarget)
                        }

                        '1' -> {
                            if (effectiveSize != 0L) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                                    "Hardlink tar entry must have zero size",
                                )
                            }
                            validateTarLinkRaw(effectiveLink, "hardlink")
                            val normalizedLinkRel = sanitizeTarEntryPath(effectiveLink, isDirectory = false)
                                ?: throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Invalid hardlink target path",
                                )
                            val hardlinkTarget = normalizedStage.resolve(normalizedLinkRel).normalize()
                            if (!hardlinkTarget.startsWith(normalizedStage) || hardlinkTarget == normalizedStage) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Hardlink target escapes staging directory",
                                )
                            }
                            if (!Files.isRegularFile(hardlinkTarget, NOFOLLOW_LINKS)) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Hardlink target must be an extracted regular file inside staging directory",
                                )
                            }
                            ensureNoSymlinkAncestors(normalizedStage, targetPath.parent)
                            Files.createDirectories(targetPath.parent)
                            if (Files.exists(targetPath, NOFOLLOW_LINKS)) {
                                throw HyNpmInstallException(
                                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                                    "Hardlink conflicts with existing entry",
                                )
                            }
                            Files.createLink(targetPath, hardlinkTarget)
                            extractedFiles++
                        }

                        else -> throw HyNpmInstallException(
                            HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                            "Unsupported tar entry typeflag '$rawTypeFlag'",
                        )
                    }
                }
            }
        } catch (exc: HyNpmInstallException) {
            throw exc
        } catch (exc: EOFException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_CORRUPT,
                "Unexpected end of gzipped tar archive",
                exc,
            )
        } catch (exc: IOException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_CORRUPT,
                sanitizeError("Failed extracting gzipped tar archive: ${exc.message}"),
                exc,
            )
        }

        if (extractedFiles == 0) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_CORRUPT,
                "Tarball contained no extractable files",
            )
        }

        for ((linkPath, relTarget) in deferredSymlinks) {
            checkNotCancelled(isCancelled)
            if (Files.exists(linkPath, NOFOLLOW_LINKS)) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Symlink conflicts with existing file",
                )
            }
            try {
                Files.createSymbolicLink(linkPath, relTarget)
            } catch (exc: IOException) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.INSTALL_IO_ERROR,
                    sanitizeError("Failed creating validated symlink: ${exc.message}"),
                    exc,
                )
            }
        }
    }

    private fun resolveBinEntryRelativePath(
        stagingRoot: Path,
        packageName: String,
        binName: String?,
    ): String {
        val packageJsonPath = stagingRoot.resolve("package.json").normalize()
        if (!Files.isRegularFile(packageJsonPath, NOFOLLOW_LINKS)) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_PACKAGE_JSON,
                "Extracted package is missing package.json",
            )
        }
        val pkgJsonSize = Files.size(packageJsonPath)
        if (pkgJsonSize > MAX_PACKAGE_JSON_BYTES) {
            throw HyNpmInstallException(
                HyNpmErrorCode.SIZE_LIMIT_EXCEEDED,
                "package.json exceeds maximum allowed size ($MAX_PACKAGE_JSON_BYTES bytes)",
            )
        }

        val rawJson = try {
            String(Files.readAllBytes(packageJsonPath), Charsets.UTF_8)
        } catch (exc: IOException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_PACKAGE_JSON,
                sanitizeError("Unable to read package.json: ${exc.message}"),
                exc,
            )
        }

        val pkgObj = parseJsonObject(rawJson, HyNpmErrorCode.INVALID_PACKAGE_JSON)
        val binNode = pkgObj.entries["bin"]
            ?: throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_PACKAGE_JSON,
                "package.json does not declare a 'bin' entrypoint",
            )

        val unscopedName = packageName.substringAfter('/')
        val rawBinRelPath = when (binNode) {
            is JsonNode.JsonString -> {
                if (binName != null && binName != unscopedName) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.ENTRY_NOT_FOUND,
                        "package.json string bin maps to '$unscopedName', not '$binName'",
                    )
                }
                binNode.value
            }
            is JsonNode.JsonObject -> {
                val selectedNode = when {
                    binName != null -> binNode.entries[binName]
                        ?: throw HyNpmInstallException(
                            HyNpmErrorCode.ENTRY_NOT_FOUND,
                            "package.json bin map does not contain '$binName'",
                        )
                    binNode.entries.containsKey(unscopedName) -> binNode.entries[unscopedName]
                    binNode.entries.size == 1 -> binNode.entries.values.first()
                    else -> binNode.entries.values.firstOrNull { it is JsonNode.JsonString && it.value.isNotBlank() }
                }
                (selectedNode as? JsonNode.JsonString)?.value
                    ?: throw HyNpmInstallException(
                        HyNpmErrorCode.INVALID_PACKAGE_JSON,
                        "package.json 'bin' map does not contain a valid string entrypoint",
                    )
            }
            else -> throw HyNpmInstallException(
                HyNpmErrorCode.INVALID_PACKAGE_JSON,
                "package.json 'bin' field must be a string or object map",
            )
        }

        val normalizedRel = normalizeBinRelativePath(rawBinRelPath)
        val resolvedEntry = stagingRoot.resolve(normalizedRel).normalize()
        val normalizedStage = stagingRoot.toAbsolutePath().normalize()
        if (!resolvedEntry.startsWith(normalizedStage) || resolvedEntry == normalizedStage) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "package.json bin entrypoint escapes package root",
            )
        }
        val canonicalStage = stagingRoot.toFile().canonicalFile
        val canonicalEntry = resolvedEntry.toFile().canonicalFile
        if (!canonicalEntry.toPath().startsWith(canonicalStage.toPath()) || canonicalEntry == canonicalStage) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "package.json bin entrypoint resolves outside package root",
            )
        }
        if (!Files.isRegularFile(resolvedEntry, NOFOLLOW_LINKS)) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ENTRY_NOT_FOUND,
                "package.json bin entrypoint file does not exist: $normalizedRel",
            )
        }
        return normalizedRel
    }

    private fun normalizeBinRelativePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000') || trimmed.contains('\\') || trimmed.contains(':')) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "Invalid package.json bin path",
            )
        }
        if (trimmed.startsWith('/')) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "Absolute package.json bin path is forbidden",
            )
        }
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == ".." }) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "Traversal segment in package.json bin path is forbidden",
            )
        }
        val cleaned = segments.dropWhile { it == "." }
        if (cleaned.isEmpty() || cleaned.any { it == "." || it == ".." }) {
            throw HyNpmInstallException(
                HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                "Invalid relative segments in package.json bin path",
            )
        }
        return cleaned.joinToString("/")
    }

    private fun replaceDirectoryAtomically(stagingDir: Path, targetDir: Path) {
        val parent = targetDir.parent
            ?: throw HyNpmInstallException(HyNpmErrorCode.INSTALL_IO_ERROR, "Target installDir has no parent")
        Files.createDirectories(parent)

        var backupDir: Path? = null
        try {
            if (Files.exists(targetDir, NOFOLLOW_LINKS)) {
                backupDir = Files.createTempDirectory(parent, ".hy-npm-old-")
                Files.delete(backupDir)
                movePathAtomicOrFallback(targetDir, backupDir)
            }
            movePathAtomicOrFallback(stagingDir, targetDir)
        } catch (exc: IOException) {
            if (backupDir != null && Files.exists(backupDir, NOFOLLOW_LINKS) && !Files.exists(targetDir, NOFOLLOW_LINKS)) {
                runCatching { movePathAtomicOrFallback(backupDir, targetDir) }
            }
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                sanitizeError("Failed atomically replacing install directory: ${exc.message}"),
                exc,
            )
        } finally {
            if (backupDir != null && Files.exists(backupDir, NOFOLLOW_LINKS)) {
                runCatching { deleteTree(backupDir) }
            }
        }
    }

    private fun persistMetadata(packageName: String, metadata: HyNpmInstalledMetadata) {
        val target = metadataFileFor(packageName)
        val parent = target.parentFile ?: ensureRootDir()
        if (!parent.exists() && !parent.mkdirs()) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                "Unable to create metadata directory",
            )
        }
        val tmp = try {
            Files.createTempFile(parent.toPath(), ".hy-npm-meta-", ".tmp").toFile()
        } catch (exc: IOException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                sanitizeError("Unable to create temp metadata file: ${exc.message}"),
                exc,
            )
        }

        var committed = false
        try {
            val payload = encodeMetadataJson(metadata).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp, false).use { out ->
                out.write(payload)
                out.flush()
                runCatching { out.fd.sync() }
            }
            movePathAtomicOrFallback(tmp.toPath(), target.toPath(), replaceExisting = true)
            committed = true
        } catch (exc: IOException) {
            throw HyNpmInstallException(
                HyNpmErrorCode.INSTALL_IO_ERROR,
                sanitizeError("Unable to persist package metadata JSON: ${exc.message}"),
                exc,
            )
        } finally {
            if (!committed) {
                runCatching { Files.deleteIfExists(tmp.toPath()) }
            }
        }
    }

    private fun ensureRootDir(): File {
        if (!installRootDir.exists()) {
            installRootDir.mkdirs()
        }
        return installRootDir.canonicalFile
    }

    private data class RegistryVersionMetadata(
        val version: String,
        val tarballUrl: String,
        val expectedIntegrity: ExpectedIntegrity,
    )

    private data class ExpectedIntegrity(
        val algorithm: String,
        val expectedBytes: ByteArray,
        val canonicalString: String,
    )

    private data class MetadataHttpResult(
        val statusCode: Int,
        val bodyText: String,
    )

    private class HttpGetResponse(
        val statusCode: Int,
        val contentLength: Long,
        val body: InputStream?,
        private val closer: () -> Unit,
    ) : Closeable {
        override fun close() {
            runCatching { body?.close() }
            runCatching { closer() }
        }
    }

    companion object {
        val DEFAULT_REGISTRIES: List<String> = listOf(
            "https://registry.npmmirror.com",
            "https://registry.npmjs.org",
        )

        const val DEFAULT_MAX_TARBALL_BYTES: Long = 64L * 1024L * 1024L
        const val DEFAULT_MAX_EXTRACTED_BYTES: Long = 256L * 1024L * 1024L
        const val DEFAULT_MAX_ENTRY_COUNT: Int = 16_384
        const val DEFAULT_MAX_METADATA_BYTES: Long = 4L * 1024L * 1024L
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 15_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 30_000
        const val MAX_REDIRECTS: Int = 5

        private const val USER_AGENT: String = "HuayuAgent/1"
        private const val HTTP_OK: Int = 200
        private const val STREAM_BUFFER_BYTES: Int = 32 * 1024
        private const val TAR_BLOCK_SIZE: Int = 512
        private const val SHA512_BYTES: Int = 64
        private const val MAX_TAR_TRAILING_PADDING: Int = 65_536
        private const val MAX_PAX_HEADER_BYTES: Long = 64L * 1024L
        private const val MAX_LONG_NAME_BYTES: Long = 4_096L
        private const val MAX_PACKAGE_JSON_BYTES: Long = 2L * 1024L * 1024L
        private const val MAX_JSON_DEPTH: Int = 64
        private const val MAX_ERROR_CHARS: Int = 512

        private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val LOOPBACK_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "::1", "[::1]")
        private val PACKAGE_SEGMENT_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,213}$")
        private val VERSION_SPEC_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
        private val SHA1_HEX_REGEX = Regex("^[0-9a-fA-F]{40}$")
        private val FORBIDDEN_URL_CHARS = setOf(
            '\'', '"', '`', '$', ';', '|', '&', '<', '>', '(', ')', '{', '}', '\\', '\u0000',
        )
        private val SECRET_REDACTION_PATTERNS = listOf(
            Regex("""(?i)\b(bearer)\s+[A-Za-z0-9._~+/=-]+"""),
            Regex("""\b(npm_[A-Za-z0-9]{16,})\b"""),
            Regex("""\b(sk-[A-Za-z0-9_-]{8,})\b"""),
            Regex("""\b(gh[pousr]_[A-Za-z0-9]{16,})\b"""),
            Regex("""(?i)\b(api[_-]?key|token|secret|password|authorization)\s*[:=]\s*[^\s"']+"""),
            Regex("""https?://[^/\s:@]+:[^/\s@]+@"""),
        )

        private val pathLocks: MutableMap<String, RefCountedLock> = HashMap()

        private class RefCountedLock(
            val lock: ReentrantLock = ReentrantLock(),
            var refs: Int = 0,
        )

        private inline fun <T> withLock(key: String, block: () -> T): T {
            val holder = synchronized(pathLocks) {
                val entry = pathLocks.getOrPut(key) { RefCountedLock() }
                entry.refs++
                entry
            }
            try {
                holder.lock.lockInterruptibly()
            } catch (exc: InterruptedException) {
                Thread.currentThread().interrupt()
                decrementLockRef(key, holder)
                throw HyNpmInstallException(HyNpmErrorCode.CANCELLED, "Installation interrupted", exc)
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

        /**
         * Validates an npm package name (unscoped or `@scope/name`), rejecting uppercase,
         * traversal segments, NUL bytes, and overly long names.
         */
        fun validatePackageName(packageName: String): String {
            require(packageName.isNotEmpty() && packageName.length <= 214) {
                "Package name length must be between 1 and 214 characters"
            }
            require(!packageName.contains('\u0000') && !packageName.contains('\\') && !packageName.contains("..")) {
                "Package name contains forbidden characters or traversal"
            }
            if (packageName.startsWith("@")) {
                val parts = packageName.split('/')
                require(parts.size == 2) { "Scoped package name must have format '@scope/name'" }
                val scope = parts[0].removePrefix("@")
                val name = parts[1]
                require(PACKAGE_SEGMENT_REGEX.matches(scope) && PACKAGE_SEGMENT_REGEX.matches(name)) {
                    "Scoped package name contains invalid characters"
                }
            } else {
                require(!packageName.contains('/') && PACKAGE_SEGMENT_REGEX.matches(packageName)) {
                    "Unscoped package name contains invalid characters"
                }
            }
            return packageName
        }

        /**
         * Validates an npm version or dist-tag specification (e.g. `latest`, `1.2.3`, `1.0.0-beta.1`).
         */
        fun validateVersionSpec(versionSpec: String): String {
            require(VERSION_SPEC_REGEX.matches(versionSpec) && !versionSpec.contains("..")) {
                "Invalid npm version or dist-tag: '$versionSpec'"
            }
            return versionSpec
        }

        /**
         * Encodes an npm package name for registry metadata URLs (`@scope/name` -> `@scope%2Fname`).
         */
        fun encodePackageName(packageName: String): String {
            val valid = validatePackageName(packageName)
            return valid.replace("/", "%2F")
        }

        /**
         * Validates a registry or tarball URL: strictly HTTPS by default; plain HTTP is permitted
         * exclusively for loopback hosts when [allowLoopbackHttp] is true.
         */
        fun validateUrl(
            rawUrl: String,
            allowLoopbackHttp: Boolean = false,
            allowQuery: Boolean = false,
        ): URI {
            val trimmed = rawUrl.trim()
            require(trimmed.isNotEmpty()) { "URL must not be blank" }
            require(trimmed.none { it <= ' ' || it == '\u007F' || it in FORBIDDEN_URL_CHARS }) {
                "URL contains forbidden whitespace, control, or special characters"
            }
            val uri = try {
                URI(trimmed)
            } catch (exc: Exception) {
                throw IllegalArgumentException("Malformed URL: ${exc.message}", exc)
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("URL missing scheme")
            val host = uri.host?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("URL missing host")
            require(host.isNotBlank()) { "URL missing host" }
            require(uri.rawUserInfo == null) { "URL must not embed credentials" }
            if (!allowQuery) {
                require(uri.rawQuery == null && uri.rawFragment == null) {
                    "Registry base URL must not contain query parameters or fragments"
                }
            }
            when (scheme) {
                "https" -> Unit
                "http" -> require(allowLoopbackHttp && host in LOOPBACK_HOSTS) {
                    "Only HTTPS URLs are allowed (got plain HTTP for host '$host')"
                }
                else -> throw IllegalArgumentException("Unsupported URL scheme '$scheme'")
            }

            val rawPath = uri.rawPath.orEmpty()
            val lowerRawPath = rawPath.lowercase(Locale.ROOT)
            require(!lowerRawPath.contains("%2e%2e") && !lowerRawPath.contains("%5c")) {
                "URL path must not contain encoded traversal sequences"
            }
            val decodedPath = uri.path.orEmpty()
            require(
                rawPath.split('/').none { it == ".." } &&
                    decodedPath.split('/').none { it == ".." },
            ) {
                "URL path must not contain '..' traversal segments"
            }
            return uri
        }

        internal fun validateRelativePath(path: String, fieldName: String) {
            require(path.isNotBlank()) { "$fieldName must not be blank" }
            require(!path.startsWith('/') && !path.startsWith('\\')) { "$fieldName must be relative" }
            require(!path.contains('\u0000') && !path.contains('\\') && !path.contains(':')) {
                "$fieldName contains forbidden characters"
            }
            val segments = path.split('/')
            require(segments.isNotEmpty() && segments.all { it.isNotEmpty() && it != "." && it != ".." }) {
                "$fieldName contains invalid path segments"
            }
        }

        internal fun packageDirRelativePath(packageName: String): String =
            "packages/$packageName"

        internal fun metadataRelativePath(packageName: String): String =
            "metadata/$packageName.json"

        internal fun extractCleanOrigin(uri: URI): String {
            val scheme = uri.scheme.lowercase(Locale.ROOT)
            val host = uri.host.lowercase(Locale.ROOT)
            val portSuffix = if (uri.port != -1) ":${uri.port}" else ""
            return "$scheme://$host$portSuffix"
        }

        internal fun encodeMetadataJson(metadata: HyNpmInstalledMetadata): String = buildString {
            append("{\n")
            append("  \"packageName\": \"").append(escapeJson(metadata.packageName)).append("\",\n")
            append("  \"version\": \"").append(escapeJson(metadata.version)).append("\",\n")
            append("  \"installDirRelativePath\": \"").append(escapeJson(metadata.installDirRelativePath)).append("\",\n")
            append("  \"entryJsRelativePath\": \"").append(escapeJson(metadata.entryJsRelativePath)).append("\",\n")
            append("  \"sha512OrShasum\": \"").append(escapeJson(metadata.sha512OrShasum)).append("\",\n")
            append("  \"registryOrigin\": \"").append(escapeJson(metadata.registryOrigin)).append("\",\n")
            append("  \"installedAtEpochMs\": ").append(metadata.installedAtEpochMs).append("\n")
            append("}\n")
        }

        internal fun decodeMetadataJson(raw: String): HyNpmInstalledMetadata {
            val obj = parseJsonObject(raw, HyNpmErrorCode.INVALID_METADATA)
            return HyNpmInstalledMetadata(
                packageName = obj.requireString("packageName"),
                version = obj.requireString("version"),
                installDirRelativePath = obj.requireString("installDirRelativePath"),
                entryJsRelativePath = obj.requireString("entryJsRelativePath"),
                sha512OrShasum = obj.requireString("sha512OrShasum"),
                registryOrigin = obj.requireString("registryOrigin"),
                installedAtEpochMs = obj.requireLong("installedAtEpochMs"),
            )
        }

        private fun encodePathSegment(segment: String): String = buildString(segment.length) {
            for (ch in segment) {
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                    append(ch)
                } else {
                    for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                        append('%')
                        append("%02X".format(b.toInt() and 0xFF))
                    }
                }
            }
        }

        private fun checkNotCancelled(isCancelled: () -> Boolean) {
            if (isCancelled()) {
                throw HyNpmInstallException(HyNpmErrorCode.CANCELLED, "npm package installation cancelled")
            }
        }

        private fun ensureStrictChild(parent: File, child: File, errorMsg: String) {
            val parentPath = parent.canonicalFile.toPath().normalize()
            val childPath = child.canonicalFile.toPath().normalize()
            if (!childPath.startsWith(parentPath) || childPath == parentPath) {
                throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION, errorMsg)
            }
        }

        private fun ensureNoSymlinkAncestors(root: Path, candidate: Path) {
            var cursor: Path? = candidate
            while (cursor != null && cursor != root) {
                if (Files.isSymbolicLink(cursor)) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                        "Refusing to traverse symlink directory during extraction",
                    )
                }
                cursor = cursor.parent
            }
        }

        private fun readBlockOrEof(input: DataInputStream, block: ByteArray): Boolean {
            var offset = 0
            while (offset < block.size) {
                val read = input.read(block, offset, block.size - offset)
                if (read < 0) {
                    if (offset == 0) return false
                    throw EOFException("Truncated tar header block")
                }
                offset += read
            }
            return true
        }

        private fun isZeroBlock(block: ByteArray): Boolean {
            for (b in block) {
                if (b != 0.toByte()) return false
            }
            return true
        }

        private fun verifyTarChecksum(header: ByteArray) {
            val checksumStr = readTarHeaderField(header, 148, 8).trim()
            val expected = checksumStr.toIntOrNull(8)
                ?: throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "Invalid tar checksum field")
            var unsignedSum = 0
            for (i in 0 until TAR_BLOCK_SIZE) {
                val b = if (i in 148..155) 32 else (header[i].toInt() and 0xFF)
                unsignedSum += b
            }
            if (unsignedSum != expected) {
                throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "Tar header checksum mismatch")
            }
        }

        private fun readTarHeaderField(header: ByteArray, offset: Int, length: Int): String {
            var nulIndex = -1
            for (i in offset until offset + length) {
                if (header[i] == 0.toByte()) {
                    nulIndex = i
                    break
                }
            }
            if (nulIndex != -1) {
                // Reject non-NUL bytes hidden after a NUL terminator inside name/link/prefix fields.
                // Note: octal checksum/size fields sometimes contain trailing space after NUL ("\0 "),
                // so allow spaces only in numeric fields (offset 100..156).
                val allowTrailingSpace = offset in 100..156
                for (i in (nulIndex + 1) until (offset + length)) {
                    val v = header[i]
                    if (v != 0.toByte() && !(allowTrailingSpace && v == 32.toByte())) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                            "Embedded NUL byte detected in tar header field",
                        )
                    }
                }
            }
            val end = if (nulIndex == -1) offset + length else nulIndex
            return try {
                header.decodeToString(offset, end, throwOnInvalidSequence = true)
            } catch (exc: CharacterCodingException) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                    "Invalid UTF-8 in tar header field",
                    exc,
                )
            }
        }

        private fun parseTarOctalLong(raw: String, fieldName: String): Long {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0L
            val parsed = trimmed.toLongOrNull(8)
                ?: throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                    "Invalid octal value in tar $fieldName field",
                )
            if (parsed < 0L) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_CORRUPT,
                    "Negative value in tar $fieldName field",
                )
            }
            return parsed
        }

        private fun readBoundedTarPayload(
            input: DataInputStream,
            size: Long,
            maxSize: Long,
            label: String,
        ): ByteArray {
            if (size < 0L || size > maxSize) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "$label size ($size) exceeds limit ($maxSize)",
                )
            }
            val bytes = ByteArray(size.toInt())
            input.readFully(bytes)
            skipTarPadding(input, size, ByteArray(TAR_BLOCK_SIZE))
            return bytes
        }

        private fun skipTarPadding(input: DataInputStream, size: Long, scratch: ByteArray) {
            val pad = ((TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE).toInt()
            if (pad > 0) {
                input.readFully(scratch, 0, pad)
            }
        }

        private fun parsePaxRecords(payload: ByteArray): Map<String, String> {
            val text = try {
                payload.decodeToString(throwOnInvalidSequence = true)
            } catch (exc: CharacterCodingException) {
                throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "Invalid UTF-8 in PAX header", exc)
            }
            val result = LinkedHashMap<String, String>()
            var pos = 0
            while (pos < text.length) {
                val spaceIdx = text.indexOf(' ', pos)
                if (spaceIdx <= pos) break
                val recordLen = text.substring(pos, spaceIdx).toIntOrNull()
                    ?: throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "Malformed PAX record length")
                if (recordLen <= 0 || pos + recordLen > text.length) {
                    throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "PAX record length out of bounds")
                }
                val recordBody = text.substring(spaceIdx + 1, pos + recordLen).removeSuffix("\n")
                val eqIdx = recordBody.indexOf('=')
                if (eqIdx > 0) {
                    val key = recordBody.substring(0, eqIdx)
                    val value = recordBody.substring(eqIdx + 1)
                    if (value.contains('\u0000')) {
                        throw HyNpmInstallException(
                            HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                            "Embedded NUL byte in PAX header value",
                        )
                    }
                    result[key] = value
                }
                pos += recordLen
            }
            return result
        }

        private fun decodeGnuLongString(payload: ByteArray, label: String): String {
            var end = payload.size
            while (end > 0 && payload[end - 1] == 0.toByte()) {
                end--
            }
            for (i in 0 until end) {
                if (payload[i] == 0.toByte()) {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                        "Embedded NUL byte in $label",
                    )
                }
            }
            return try {
                payload.decodeToString(0, end, throwOnInvalidSequence = true)
            } catch (exc: CharacterCodingException) {
                throw HyNpmInstallException(HyNpmErrorCode.ARCHIVE_CORRUPT, "Invalid UTF-8 in $label", exc)
            }
        }

        private fun validateTarLinkRaw(link: String, kind: String) {
            if (link.isEmpty()) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Empty tar $kind target",
                )
            }
            if (link.contains('\u0000') || link.contains('\\') || link.contains(':')) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Forbidden characters in tar $kind target",
                )
            }
        }

        /**
         * Validates and normalizes a tar entry path, stripping the leading `"package/"` component.
         * Returns `null` only for the root directory entry itself (`"package/"`, `"package"`, or `"."`).
         */
        internal fun sanitizeTarEntryPath(rawPath: String, isDirectory: Boolean): String? {
            if (rawPath.isEmpty()) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Empty tar entry path",
                )
            }
            if (rawPath.contains('\u0000') || rawPath.contains('\\') || rawPath.contains(':')) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Tar entry path contains forbidden characters",
                )
            }
            if (rawPath.startsWith('/')) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Absolute tar entry path rejected",
                )
            }

            val rawSegments = rawPath.split('/')
            for (seg in rawSegments) {
                if (seg == "..") {
                    throw HyNpmInstallException(
                        HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                        "Path traversal ('..') tar entry rejected",
                    )
                }
            }

            var segments = rawSegments.filter { it.isNotEmpty() }.dropWhile { it == "." }
            if (segments.isEmpty()) {
                if (isDirectory) return null
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Invalid root file tar entry",
                )
            }

            if (segments.first() == "package") {
                segments = segments.drop(1)
            }

            if (segments.isEmpty()) {
                if (isDirectory) return null
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Regular file cannot be named 'package' root",
                )
            }

            if (segments.any { it == "." || it == ".." }) {
                throw HyNpmInstallException(
                    HyNpmErrorCode.ARCHIVE_SECURITY_VIOLATION,
                    "Dot segment inside tar entry path rejected",
                )
            }
            return segments.joinToString("/")
        }

        private fun movePathAtomicOrFallback(source: Path, target: Path, replaceExisting: Boolean = false) {
            try {
                if (replaceExisting) {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                }
            } catch (_: AtomicMoveNotSupportedException) {
                if (replaceExisting) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(source, target)
                }
            }
        }

        private fun deleteTree(path: Path) {
            if (!Files.exists(path, NOFOLLOW_LINKS)) return
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                Files.newDirectoryStream(path).use { children ->
                    for (child in children) {
                        deleteTree(child)
                    }
                }
            }
            Files.deleteIfExists(path)
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        internal fun sanitizeError(raw: String, maxChars: Int = MAX_ERROR_CHARS): String {
            var clean = raw
                .replace('\r', ' ')
                .replace('\n', ' ')
                .filter { it == '\t' || it >= ' ' }
                .trim()
            for (pattern in SECRET_REDACTION_PATTERNS) {
                clean = pattern.replace(clean) { match ->
                    if (match.value.startsWith("http", ignoreCase = true)) {
                        "https://[REDACTED]@"
                    } else {
                        "[REDACTED]"
                    }
                }
            }
            return if (clean.length > maxChars) clean.take(maxChars) else clean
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

        private fun parseJsonObject(raw: String, errorCode: HyNpmErrorCode): JsonNode.JsonObject {
            val node = try {
                MinimalJsonParser(raw, MAX_JSON_DEPTH).parse()
            } catch (exc: IllegalArgumentException) {
                throw HyNpmInstallException(
                    errorCode,
                    sanitizeError("Malformed JSON: ${exc.message}"),
                    exc,
                )
            }
            return node as? JsonNode.JsonObject
                ?: throw HyNpmInstallException(errorCode, "Expected top-level JSON object")
        }
    }
}

private sealed interface JsonNode {
    data class JsonObject(val entries: Map<String, JsonNode>) : JsonNode {
        fun stringOrNull(key: String): String? = (entries[key] as? JsonString)?.value
        fun objOrNull(key: String): JsonObject? = entries[key] as? JsonObject
        fun requireString(key: String): String =
            stringOrNull(key) ?: throw IllegalArgumentException("Missing string field '$key'")
        fun requireLong(key: String): Long {
            val raw = (entries[key] as? JsonNumber)?.raw
                ?: throw IllegalArgumentException("Missing numeric field '$key'")
            return raw.toLongOrNull() ?: throw IllegalArgumentException("Field '$key' is not an integer")
        }
    }

    data class JsonArray(val items: List<JsonNode>) : JsonNode
    data class JsonString(val value: String) : JsonNode
    data class JsonNumber(val raw: String) : JsonNode
    data class JsonBool(val value: Boolean) : JsonNode
    data object JsonNull : JsonNode
}

/**
 * Minimal pure-Kotlin RFC-8259 JSON parser with bounded nesting depth.
 * Avoids `org.json` Android stubbing issues on pure JVM unit tests with zero external dependencies.
 */
private class MinimalJsonParser(
    private val input: String,
    private val maxDepth: Int,
) {
    private var idx = 0

    fun parse(): JsonNode {
        skipWhitespace()
        val value = parseValue(depth = 0)
        skipWhitespace()
        if (idx != input.length) {
            throw IllegalArgumentException("Unexpected trailing content at index $idx")
        }
        return value
    }

    private fun parseValue(depth: Int): JsonNode {
        if (depth > maxDepth) {
            throw IllegalArgumentException("JSON nesting depth exceeds $maxDepth")
        }
        skipWhitespace()
        if (idx >= input.length) {
            throw IllegalArgumentException("Unexpected end of JSON input")
        }
        return when (input[idx]) {
            '{' -> parseObject(depth + 1)
            '[' -> parseArray(depth + 1)
            '"' -> JsonNode.JsonString(parseString())
            't' -> parseLiteral("true", JsonNode.JsonBool(true))
            'f' -> parseLiteral("false", JsonNode.JsonBool(false))
            'n' -> parseLiteral("null", JsonNode.JsonNull)
            '-', in '0'..'9' -> JsonNode.JsonNumber(parseNumber())
            else -> throw IllegalArgumentException("Unexpected character '${input[idx]}' at index $idx")
        }
    }

    private fun parseObject(depth: Int): JsonNode.JsonObject {
        expect('{')
        val result = LinkedHashMap<String, JsonNode>()
        skipWhitespace()
        if (peek() == '}') {
            idx++
            return JsonNode.JsonObject(result)
        }
        while (true) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue(depth)
            result[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> idx++
                '}' -> {
                    idx++
                    return JsonNode.JsonObject(result)
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' at index $idx")
            }
        }
    }

    private fun parseArray(depth: Int): JsonNode.JsonArray {
        expect('[')
        val items = ArrayList<JsonNode>()
        skipWhitespace()
        if (peek() == ']') {
            idx++
            return JsonNode.JsonArray(items)
        }
        while (true) {
            items.add(parseValue(depth))
            skipWhitespace()
            when (peek()) {
                ',' -> idx++
                ']' -> {
                    idx++
                    return JsonNode.JsonArray(items)
                }
                else -> throw IllegalArgumentException("Expected ',' or ']' at index $idx")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val out = StringBuilder()
        while (idx < input.length) {
            val ch = input[idx++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> {
                    if (idx >= input.length) throw IllegalArgumentException("Unterminated string escape")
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
                            val code = hex.toIntOrNull(16)
                                ?: throw IllegalArgumentException("Invalid unicode escape '\\u$hex'")
                            out.append(code.toChar())
                            idx += 4
                        }
                        else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                    }
                }
                ch < ' ' -> throw IllegalArgumentException("Unescaped control character in JSON string")
                else -> out.append(ch)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun parseNumber(): String {
        val start = idx
        if (peek() == '-') idx++
        if (peek() == '0') {
            idx++
        } else if (peek() in '1'..'9') {
            while (peek() in '0'..'9') idx++
        } else {
            throw IllegalArgumentException("Invalid JSON number at index $idx")
        }
        if (peek() == '.') {
            idx++
            if (peek() !in '0'..'9') throw IllegalArgumentException("Invalid fractional JSON number at index $idx")
            while (peek() in '0'..'9') idx++
        }
        if (peek() == 'e' || peek() == 'E') {
            idx++
            if (peek() == '+' || peek() == '-') idx++
            if (peek() !in '0'..'9') throw IllegalArgumentException("Invalid exponent in JSON number at index $idx")
            while (peek() in '0'..'9') idx++
        }
        return input.substring(start, idx)
    }

    private fun parseLiteral(literal: String, node: JsonNode): JsonNode {
        if (!input.regionMatches(idx, literal, 0, literal.length)) {
            throw IllegalArgumentException("Expected '$literal' at index $idx")
        }
        idx += literal.length
        return node
    }

    private fun skipWhitespace() {
        while (idx < input.length) {
            when (input[idx]) {
                ' ', '\t', '\r', '\n' -> idx++
                else -> return
            }
        }
    }

    private fun peek(): Char = if (idx < input.length) input[idx] else '\u0000'

    private fun expect(expected: Char) {
        if (idx >= input.length || input[idx] != expected) {
            throw IllegalArgumentException("Expected '$expected' at index $idx")
        }
        idx++
    }
}
