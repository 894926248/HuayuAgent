package com.huayu.agent.platform.exec

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Installation strategy used by [HyCliInstaller] for a cataloged official CLI.
 * Zero third-party binaries are bundled inside the APK.
 */
enum class HyCliInstallMethod {
    /** Official HTTPS script fetched and executed using allowlisted static catalog commands. */
    Script,

    /** Official npm package installed directly via argv (`npm install -g ...`, zero `sh -c`). */
    Npm,
}

enum class HyCliRuntimeKind { EmbeddedNode, NativeLinuxTerminal }

/**
 * Immutable catalog entry describing an officially supported Agent CLI.
 */
data class HyCliCatalogEntry(
    val id: String,
    val displayName: String,
    val officialUrl: String,
    val npmPackage: String?,
    val binaryName: String,
    val versionArgs: List<String> = listOf("--version"),
    val installMethod: HyCliInstallMethod,
    internal val staticDownloadCommand: String? = null,
    internal val staticInstallCommand: String? = null,
    internal val staticUninstallCommand: String? = null,
    val runtimeKind: HyCliRuntimeKind = if (installMethod == HyCliInstallMethod.Npm) {
        HyCliRuntimeKind.EmbeddedNode
    } else {
        HyCliRuntimeKind.NativeLinuxTerminal
    },
) {
    init {
        HyCliInstaller.validateCliId(id)
        require(displayName.isNotBlank()) { "HyCliCatalogEntry displayName must not be blank" }
        HyCliInstaller.validateHttpsUrl(officialUrl)
        require(BINARY_NAME_REGEX.matches(binaryName)) {
            "HyCliCatalogEntry binaryName contains invalid characters: '$binaryName'"
        }
        require(versionArgs.isNotEmpty() && versionArgs.all { it.isNotBlank() && !it.contains('\u0000') }) {
            "HyCliCatalogEntry versionArgs must be non-empty and free of NUL bytes"
        }
        when (installMethod) {
            HyCliInstallMethod.Npm -> {
                require(!npmPackage.isNullOrBlank() && NPM_PACKAGE_REGEX.matches(npmPackage)) {
                    "Npm CLI '$id' must declare a valid npmPackage"
                }
            }
            HyCliInstallMethod.Script -> {
                require(!staticDownloadCommand.isNullOrBlank()) {
                    "Script CLI '$id' must declare a static download command"
                }
                require(!staticInstallCommand.isNullOrBlank()) {
                    "Script CLI '$id' must declare a static install command"
                }
                require(!staticUninstallCommand.isNullOrBlank()) {
                    "Script CLI '$id' must declare a static uninstall command"
                }
            }
        }
    }

    companion object {
        internal val BINARY_NAME_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
        internal val NPM_PACKAGE_REGEX = Regex("^(@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]{0,63}$")
    }
}

/**
 * Built-in catalog of officially supported Agent CLIs aligned with `crates/rpc/src/accounts.rs`.
 * Every URL is HTTPS-only and every shell command is a compile-time static constant.
 */
object HyCliCatalog {
    const val DEFAULT_CHINA_NPM_REGISTRY: String = "https://registry.npmmirror.com"

    val entries: List<HyCliCatalogEntry> = listOf(
        HyCliCatalogEntry(
            id = "agy",
            displayName = "Antigravity CLI",
            officialUrl = "https://antigravity.google/cli",
            npmPackage = null,
            binaryName = "agy",
            versionArgs = listOf("--version"),
            installMethod = HyCliInstallMethod.Script,
            staticDownloadCommand =
                "set -eu; umask 077; mkdir -p \"\$HOME/.cache/huayu-cli\"; " +
                    "curl -fsSL --proto '=https' --tlsv1.2 https://antigravity.google/cli " +
                    "-o \"\$HOME/.cache/huayu-cli/agy.install.sh\"",
            staticInstallCommand =
                "set -eu; trap 'rm -f \"\$HOME/.cache/huayu-cli/agy.install.sh\"' EXIT; " +
                    "sh \"\$HOME/.cache/huayu-cli/agy.install.sh\"",
            staticUninstallCommand =
                "set -eu; target=\"\$(command -v agy || true)\"; " +
                    "if [ -n \"\$target\" ]; then rm -f \"\$target\"; fi; " +
                    "rm -f \"\$HOME/.local/bin/agy\" \"\$HOME/.cache/huayu-cli/agy.install.sh\"",
        ),
        HyCliCatalogEntry(
            id = "codex",
            displayName = "OpenAI Codex CLI",
            officialUrl = "https://developers.openai.com/codex/cli/",
            npmPackage = "@openai/codex",
            binaryName = "codex",
            versionArgs = listOf("--version"),
            installMethod = HyCliInstallMethod.Npm,
        ),
        HyCliCatalogEntry(
            id = "claude",
            displayName = "Claude Code CLI",
            officialUrl = "https://claude.ai/install.sh",
            npmPackage = "@anthropic-ai/claude-code",
            binaryName = "claude",
            versionArgs = listOf("--version"),
            installMethod = HyCliInstallMethod.Script,
            staticDownloadCommand =
                "set -eu; umask 077; mkdir -p \"\$HOME/.cache/huayu-cli\"; " +
                    "curl -fsSL --proto '=https' --tlsv1.2 https://claude.ai/install.sh " +
                    "-o \"\$HOME/.cache/huayu-cli/claude.install.sh\"",
            staticInstallCommand =
                "set -eu; trap 'rm -f \"\$HOME/.cache/huayu-cli/claude.install.sh\"' EXIT; " +
                    "sh \"\$HOME/.cache/huayu-cli/claude.install.sh\"",
            staticUninstallCommand =
                "set -eu; target=\"\$(command -v claude || true)\"; " +
                    "if [ -n \"\$target\" ]; then rm -f \"\$target\"; fi; " +
                    "rm -f \"\$HOME/.local/bin/claude\" \"\$HOME/.cache/huayu-cli/claude.install.sh\"",
        ),
        HyCliCatalogEntry(
            id = "gemini",
            displayName = "Gemini CLI",
            officialUrl = "https://geminicli.com/",
            npmPackage = "@google/gemini-cli",
            binaryName = "gemini",
            versionArgs = listOf("--version"),
            installMethod = HyCliInstallMethod.Npm,
        ),
        HyCliCatalogEntry(
            id = "opencode",
            displayName = "OpenCode CLI",
            officialUrl = "https://opencode.ai/install",
            npmPackage = "opencode-ai",
            binaryName = "opencode",
            versionArgs = listOf("--version"),
            installMethod = HyCliInstallMethod.Script,
            staticDownloadCommand =
                "set -eu; umask 077; mkdir -p \"\$HOME/.cache/huayu-cli\"; " +
                    "curl -fsSL --proto '=https' --tlsv1.2 https://opencode.ai/install " +
                    "-o \"\$HOME/.cache/huayu-cli/opencode.install.sh\"",
            staticInstallCommand =
                "set -eu; trap 'rm -f \"\$HOME/.cache/huayu-cli/opencode.install.sh\"' EXIT; " +
                    "sh \"\$HOME/.cache/huayu-cli/opencode.install.sh\"",
            staticUninstallCommand =
                "set -eu; target=\"\$(command -v opencode || true)\"; " +
                    "if [ -n \"\$target\" ]; then rm -f \"\$target\"; fi; " +
                    "rm -f \"\$HOME/.local/bin/opencode\" \"\$HOME/.cache/huayu-cli/opencode.install.sh\"",
        ),
    )

    private val entriesById: Map<String, HyCliCatalogEntry> = entries.associateBy { it.id }

    private val staticCommandAllowlist: Set<String> = buildSet {
        for (entry in entries) {
            entry.staticDownloadCommand?.let(::add)
            entry.staticInstallCommand?.let(::add)
            entry.staticUninstallCommand?.let(::add)
        }
    }

    fun findById(cliId: String): HyCliCatalogEntry? =
        entriesById[cliId.trim().lowercase(Locale.ROOT)]

    fun allowedStaticCommands(): Set<String> = staticCommandAllowlist
}

/**
 * Mirror preferences for CLI installation/upgrades.
 * Contains no secrets or auth tokens; every custom URL must be strictly HTTPS-only.
 */
data class HyCliMirrorConfig(
    val preferChinaMirror: Boolean = false,
    val customRegistryUrl: String? = null,
)

/**
 * Non-secret installation metadata persisted locally as JSON after verification succeeds.
 */
data class HyCliInstallMetadata(
    val version: String,
    val backend: HyExecBackendKind,
    val installedAtEpochMs: Long,
    val binaryName: String,
) {
    init {
        require(version.isNotBlank()) { "HyCliInstallMetadata version must not be blank" }
        require(backend in setOf(HyExecBackendKind.HyShell, HyExecBackendKind.HyVm, HyExecBackendKind.HyExtBridge)) {
            "Unsupported CLI backend: $backend"
        }
        require(installedAtEpochMs >= 0L) { "HyCliInstallMetadata installedAtEpochMs must be non-negative" }
        require(HyCliCatalogEntry.BINARY_NAME_REGEX.matches(binaryName)) {
            "HyCliInstallMetadata binaryName contains invalid characters"
        }
    }
}

/**
 * Structured error codes returned by [HyCliInstaller].
 */
enum class HyCliErrorCode {
    UNKNOWN_CLI,
    INVALID_URL,
    UNSUPPORTED_BACKEND,
    MISSING_RUNTIME,
    DOWNLOAD_FAILED,
    INSTALL_FAILED,
    VERIFICATION_FAILED,
    UNINSTALL_FAILED,
    METADATA_ERROR,
}

/**
 * Structured, redacted error descriptor returned inside [HyCliInstallState.Failed],
 * [HyCliStatus.Error], and [HyCliUninstallResult.Failed].
 */
data class HyCliError(
    val code: HyCliErrorCode,
    val message: String,
    val exitCode: Int? = null,
)

/**
 * One-tap CLI installer state machine:
 * `Idle -> ResolvingBackend -> Downloading -> Installing -> Verifying -> Installed | Failed | Cancelled`
 */
sealed interface HyCliInstallState {
    data object Idle : HyCliInstallState

    data class ResolvingBackend(val cliId: String) : HyCliInstallState

    data class Downloading(
        val cliId: String,
        val backend: HyExecBackendKind,
        val detail: String,
    ) : HyCliInstallState

    data class Installing(
        val cliId: String,
        val backend: HyExecBackendKind,
        val detail: String,
    ) : HyCliInstallState

    data class Verifying(
        val cliId: String,
        val backend: HyExecBackendKind,
    ) : HyCliInstallState

    data class Installed(
        val cliId: String,
        val metadata: HyCliInstallMetadata,
    ) : HyCliInstallState

    data class Failed(
        val cliId: String,
        val error: HyCliError,
    ) : HyCliInstallState

    data class Cancelled(
        val cliId: String,
        val stage: String,
    ) : HyCliInstallState
}

/**
 * Live progress event emitted during [HyCliInstaller.install] and [HyCliInstaller.upgrade].
 */
data class HyCliProgress(
    val cliId: String,
    val state: HyCliInstallState,
    val progressFraction: Float,
)

/**
 * Result of probing a CLI's current installation status via `--version`.
 */
sealed interface HyCliStatus {
    data class Installed(
        val cliId: String,
        val version: String,
        val backend: HyExecBackendKind,
        val metadata: HyCliInstallMetadata?,
    ) : HyCliStatus

    data class NotInstalled(
        val cliId: String,
        val reason: String? = null,
    ) : HyCliStatus

    data class MissingRuntime(
        val cliId: String,
        val message: String,
    ) : HyCliStatus

    data class UnknownCli(val cliId: String) : HyCliStatus

    data class Error(
        val cliId: String,
        val error: HyCliError,
    ) : HyCliStatus
}

/**
 * Outcome returned by [HyCliInstaller.uninstall].
 */
sealed interface HyCliUninstallResult {
    data class Success(
        val cliId: String,
        val backend: HyExecBackendKind,
    ) : HyCliUninstallResult

    data class Failed(
        val cliId: String,
        val error: HyCliError,
    ) : HyCliUninstallResult

    data class Cancelled(val cliId: String) : HyCliUninstallResult
}

/**
 * Uses the HTTPS registry and embedded Node for npm packages when configured. Other
 * installations route through [HyExecRouter] (`HyVm` preferred, `HyExtBridge` fallback).
 *
 * Security invariants:
 * - Zero bundled third-party CLI binaries.
 * - Strict HTTPS-only URL enforcement (rejects `http://`, embedded credentials, path traversal).
 * - Zero shell interpolation: `sh -c` is invoked exclusively with compile-time static commands
 *   from [HyCliCatalog.allowedStaticCommands]; npm installs pass pure argv arrays.
 * - Zero plaintext auth tokens/keys in logs, error messages, or persisted metadata JSON.
 * - Isolated per-account `HOME` resolution with strict `[a-zA-Z0-9._-]` validation and canonical
 *   path escape rejection.
 */
class HyCliInstaller(
    private val router: HyExecRouter,
    private val metadataDir: File,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val commandTimeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
    private val verifyTimeoutMs: Long = DEFAULT_VERIFY_TIMEOUT_MS,
    private val npmInstaller: HyNpmRegistryInstaller? = null,
    private val nodeRunner: HyNodeRunner? = null,
    // AVF availability alone does not imply executable storage for native Linux packages.
    private val vmSupportsNativeLinuxClis: Boolean = false,
    private val linuxBridge: HyLinuxBridgeClient? = null,
) {
    @Volatile
    var currentState: HyCliInstallState = HyCliInstallState.Idle
        private set

    /**
     * Installs an officially cataloged CLI via [HyExecRouter] with live state transitions.
     */
    suspend fun install(
        cliId: String,
        preferredBackend: HyExecBackendKind? = null,
        mirrorConfig: HyCliMirrorConfig = HyCliMirrorConfig(),
        onProgress: (HyCliProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): HyCliInstallState = runInstallOrUpgrade(
        cliId = cliId,
        isUpgrade = false,
        preferredBackend = preferredBackend,
        mirrorConfig = mirrorConfig,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Upgrades an officially cataloged CLI via [HyExecRouter] with live state transitions.
     */
    suspend fun upgrade(
        cliId: String,
        preferredBackend: HyExecBackendKind? = null,
        mirrorConfig: HyCliMirrorConfig = HyCliMirrorConfig(),
        onProgress: (HyCliProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): HyCliInstallState = runInstallOrUpgrade(
        cliId = cliId,
        isUpgrade = true,
        preferredBackend = preferredBackend,
        mirrorConfig = mirrorConfig,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Checks whether [cliId] is installed in the active Linux backend by running its
     * `--version` check safely as a pure argv array.
     */
    suspend fun checkStatus(
        cliId: String,
        preferredBackend: HyExecBackendKind? = null,
    ): HyCliStatus {
        val entry = HyCliCatalog.findById(cliId) ?: return HyCliStatus.UnknownCli(cliId)
        if (useBridge(entry, preferredBackend)) {
            return viaBridge(entry, { HyCliStatus.MissingRuntime(cliId, it.message) }) { bridge ->
                val result = bridge.checkVersion(cliId)
                when {
                    result.exitCode == 127 -> {
                        Files.deleteIfExists(metadataFileFor(cliId).toPath())
                        HyCliStatus.NotInstalled(cliId)
                    }
                    !result.ok -> HyCliStatus.Error(cliId, HyCliError(HyCliErrorCode.VERIFICATION_FAILED, "Linux bridge", result.exitCode))
                    else -> {
                        val meta = recordBridgeVersion(entry, requireNotNull(result.version), loadMetadata(cliId)?.installedAtEpochMs ?: clockMs())
                        HyCliStatus.Installed(cliId, meta.version, meta.backend, meta)
                    }
                }
            }
        }
        if (entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode && npmInstaller != null && entry.npmPackage != null) {
            return withContext(Dispatchers.IO) {
                try {
                    val pkg = entry.npmPackage
                    val npm = npmInstaller.loadInstalledMetadata(pkg)
                        ?: return@withContext HyCliStatus.NotInstalled(entry.id)
                    val dir = npmInstaller.resolveInstallDir(pkg)
                    val js = File(dir, npm.entryJsRelativePath).canonicalFile
                    if (npm.packageName != pkg || !js.toPath().startsWith(dir.toPath())) {
                        return@withContext HyCliStatus.Error(entry.id, HyCliError(HyCliErrorCode.METADATA_ERROR, "Invalid npm metadata"))
                    }
                    if (!js.isFile) return@withContext HyCliStatus.NotInstalled(entry.id, "Missing npm entry")
                    verifyNpm(entry, dir, js, npm.version, npm.installedAtEpochMs)
                } catch (exc: IOException) {
                    HyCliStatus.Error(entry.id, HyCliError(HyCliErrorCode.VERIFICATION_FAILED, sanitizeOutput(exc.toString())))
                }
            }
        }
        val backend = when (val resolved = resolveLinuxBackend(entry, preferredBackend)) {
            is BackendResolution.Selected -> resolved.kind
            is BackendResolution.Failed -> {
                return if (resolved.error.code == HyCliErrorCode.MISSING_RUNTIME) {
                    HyCliStatus.MissingRuntime(entry.id, resolved.error.message)
                } else {
                    HyCliStatus.Error(entry.id, resolved.error)
                }
            }
        }

        val result = router.execute(
            HyExecRequest(
                command = entry.binaryName,
                args = entry.versionArgs,
                preferredBackend = backend,
                allowFallback = false,
                commandId = "hycli-status-${entry.id}",
                timeoutMs = verifyTimeoutMs,
            ),
        )

        if (result.timedOut) {
            return HyCliStatus.Error(
                cliId = entry.id,
                error = HyCliError(
                    code = HyCliErrorCode.VERIFICATION_FAILED,
                    message = "Version check timed out for ${entry.id}",
                    exitCode = result.exitCode,
                ),
            )
        }

        if (result.exitCode == 0) {
            val version = parseVersion(result.stdout) ?: parseVersion(result.stderr) ?: "unknown"
            val metadata = loadMetadata(entry.id)
            return HyCliStatus.Installed(
                cliId = entry.id,
                version = version,
                backend = result.backendUsed,
                metadata = metadata,
            )
        }

        val reason = sanitizeOutput(result.stderr.ifBlank { result.stdout.ifBlank { "exit=${result.exitCode}" } })
        return HyCliStatus.NotInstalled(cliId = entry.id, reason = reason)
    }

    /**
     * Uninstalls [cliId] from the active Linux backend and removes its local metadata JSON.
     */
    @OptIn(ExperimentalPathApi::class)
    suspend fun uninstall(
        cliId: String,
        preferredBackend: HyExecBackendKind? = null,
        isCancelled: () -> Boolean = { false },
    ): HyCliUninstallResult {
        val entry = HyCliCatalog.findById(cliId)
            ?: return HyCliUninstallResult.Failed(
                cliId = cliId,
                error = HyCliError(
                    code = HyCliErrorCode.UNKNOWN_CLI,
                    message = "Unknown CLI id: '${sanitizeOutput(cliId, 64)}'",
                ),
            )

        if (isCancelled()) {
            return HyCliUninstallResult.Cancelled(entry.id)
        }

        if (useBridge(entry, preferredBackend)) {
            return viaBridge(entry, { HyCliUninstallResult.Failed(cliId, it) }) { bridge ->
                if (isCancelled()) return@viaBridge HyCliUninstallResult.Cancelled(cliId)
                val result = bridge.uninstall(cliId)
                if (!result.ok) return@viaBridge HyCliUninstallResult.Failed(cliId,
                    HyCliError(HyCliErrorCode.UNINSTALL_FAILED, result.stderr, result.exitCode))
                Files.deleteIfExists(metadataFileFor(cliId).toPath())
                currentState = HyCliInstallState.Idle
                HyCliUninstallResult.Success(cliId, HyExecBackendKind.HyExtBridge)
            }
        }

        if (entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode && npmInstaller != null && entry.npmPackage != null) {
            return withContext(Dispatchers.IO) {
                try {
                    val dir = npmInstaller.resolveInstallDir(entry.npmPackage).toPath()
                    // Do not follow links in a package when removing it.
                    dir.deleteRecursively()
                    Files.deleteIfExists(npmInstaller.metadataFileFor(entry.npmPackage).toPath())
                    Files.deleteIfExists(metadataFileFor(entry.id).toPath())
                    currentState = HyCliInstallState.Idle
                    HyCliUninstallResult.Success(entry.id, HyExecBackendKind.HyShell)
                } catch (exc: IOException) {
                    HyCliUninstallResult.Failed(entry.id, HyCliError(HyCliErrorCode.UNINSTALL_FAILED, sanitizeOutput(exc.toString())))
                }
            }
        }

        val backend = when (val resolved = resolveLinuxBackend(entry, preferredBackend)) {
            is BackendResolution.Selected -> resolved.kind
            is BackendResolution.Failed -> {
                return HyCliUninstallResult.Failed(entry.id, resolved.error)
            }
        }

        if (isCancelled()) {
            return HyCliUninstallResult.Cancelled(entry.id)
        }

        val request = when (entry.installMethod) {
            HyCliInstallMethod.Npm -> HyExecRequest(
                command = "npm",
                args = listOf("uninstall", "-g", requireNotNull(entry.npmPackage)),
                preferredBackend = backend,
                allowFallback = false,
                commandId = "hycli-uninstall-${entry.id}",
                timeoutMs = commandTimeoutMs,
            )
            HyCliInstallMethod.Script -> {
                val cmd = requireAllowlistedCommand(entry.staticUninstallCommand)
                    ?: return HyCliUninstallResult.Failed(
                        cliId = entry.id,
                        error = HyCliError(
                            code = HyCliErrorCode.UNINSTALL_FAILED,
                            message = "Uninstall command is not allowlisted for ${entry.id}",
                        ),
                    )
                HyExecRequest(
                    command = "sh",
                    args = listOf("-c", cmd),
                    preferredBackend = backend,
                    allowFallback = false,
                    commandId = "hycli-uninstall-${entry.id}",
                    timeoutMs = commandTimeoutMs,
                )
            }
        }

        val result = router.execute(request)
        if (isCancelled()) {
            router.cancelActive(request.commandId)
            return HyCliUninstallResult.Cancelled(entry.id)
        }

        if (result.exitCode != 0 || result.timedOut) {
            val detail = if (result.timedOut) {
                "Uninstall timed out for ${entry.id}"
            } else {
                sanitizeOutput(result.stderr.ifBlank { "Uninstall failed with exit code ${result.exitCode}" })
            }
            return HyCliUninstallResult.Failed(
                cliId = entry.id,
                error = HyCliError(
                    code = HyCliErrorCode.UNINSTALL_FAILED,
                    message = detail,
                    exitCode = result.exitCode,
                ),
            )
        }

        deleteMetadata(entry.id)
        currentState = HyCliInstallState.Idle
        return HyCliUninstallResult.Success(cliId = entry.id, backend = result.backendUsed)
    }

    /**
     * Loads persisted non-secret metadata JSON for [cliId], or null when absent/corrupt.
     */
    fun loadMetadata(cliId: String): HyCliInstallMetadata? {
        val entry = HyCliCatalog.findById(cliId) ?: return null
        val file = runCatching { metadataFileFor(entry.id) }.getOrNull() ?: return null
        if (!file.isFile) return null
        return runCatching {
            decodeMetadataJson(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private suspend fun runInstallOrUpgrade(
        cliId: String,
        isUpgrade: Boolean,
        preferredBackend: HyExecBackendKind?,
        mirrorConfig: HyCliMirrorConfig,
        onProgress: (HyCliProgress) -> Unit,
        isCancelled: () -> Boolean,
    ): HyCliInstallState {
        var lastFraction = 0.0f
        fun emit(state: HyCliInstallState, fraction: Float = lastFraction): HyCliInstallState {
            lastFraction = fraction
            currentState = state
            onProgress(HyCliProgress(cliId = cliId, state = state, progressFraction = fraction))
            return state
        }

        emit(HyCliInstallState.Idle, 0.0f)

        val entry = HyCliCatalog.findById(cliId)
            ?: return emit(
                HyCliInstallState.Failed(
                    cliId = cliId,
                    error = HyCliError(
                        code = HyCliErrorCode.UNKNOWN_CLI,
                        message = "Unknown CLI id: '${sanitizeOutput(cliId, 64)}'",
                    ),
                ),
            )

        if (isCancelled()) {
            return emit(HyCliInstallState.Cancelled(entry.id, stage = "Idle"))
        }

        // Validate official URL and optional custom mirror URL strictly as HTTPS-only.
        val resolvedRegistryUrl = try {
            validateHttpsUrl(entry.officialUrl)
            resolveValidatedRegistryUrl(mirrorConfig)
        } catch (exc: IllegalArgumentException) {
            return emit(
                HyCliInstallState.Failed(
                    cliId = entry.id,
                    error = HyCliError(
                        code = HyCliErrorCode.INVALID_URL,
                        message = sanitizeOutput(exc.message ?: "Invalid HTTPS URL"),
                    ),
                ),
            )
        }

        // State: ResolvingBackend
        emit(HyCliInstallState.ResolvingBackend(entry.id), 0.1f)
        if (isCancelled()) {
            return emit(HyCliInstallState.Cancelled(entry.id, stage = "ResolvingBackend"))
        }

        if (useBridge(entry, preferredBackend)) {
            val state = viaBridge<HyCliInstallState>(entry, { HyCliInstallState.Failed(cliId, it) }) { bridge ->
                if (isCancelled()) return@viaBridge HyCliInstallState.Cancelled(cliId, "ResolvingBackend")
                emit(HyCliInstallState.Installing(cliId, HyExecBackendKind.HyExtBridge, entry.displayName), 0.4f)
                val result = bridge.install(cliId)
                if (!result.ok) return@viaBridge HyCliInstallState.Failed(cliId,
                    HyCliError(HyCliErrorCode.INSTALL_FAILED, result.stderr, result.exitCode))
                emit(HyCliInstallState.Verifying(cliId, HyExecBackendKind.HyExtBridge), 0.9f)
                val meta = recordBridgeVersion(entry, requireNotNull(result.version), clockMs())
                HyCliInstallState.Installed(cliId, meta)
            }
            return emit(state, if (state is HyCliInstallState.Installed) 1f else lastFraction)
        }

        if (entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode && npmInstaller != null && entry.npmPackage != null) {
            val backend = HyExecBackendKind.HyShell // App-native runtime, not a Linux VM or external bridge.
            emit(HyCliInstallState.Downloading(entry.id, backend, "Fetching ${entry.npmPackage}@latest"), 0.35f)
            var errorCode = HyCliErrorCode.INSTALL_FAILED
            try {
                val npm = withContext(Dispatchers.IO) {
                    npmInstaller.install(entry.npmPackage, versionOrLatest = "latest", isCancelled = isCancelled)
                }
                emit(HyCliInstallState.Installing(entry.id, backend, "Installed ${entry.displayName} package"), 0.7f)
                if (isCancelled()) return emit(HyCliInstallState.Cancelled(entry.id, "Installing"))
                emit(HyCliInstallState.Verifying(entry.id, backend), 0.9f)
                if (isCancelled()) return emit(HyCliInstallState.Cancelled(entry.id, "Verifying"))
                errorCode = HyCliErrorCode.VERIFICATION_FAILED
                val status = withContext(Dispatchers.IO) {
                    verifyNpm(entry, npm.installDir, npm.entryJsPath, npm.version, clockMs())
                }
                if (isCancelled()) return emit(HyCliInstallState.Cancelled(entry.id, "Verifying"))
                if (status is HyCliStatus.Error) return emit(HyCliInstallState.Failed(entry.id, status.error))
                val metadata = requireNotNull((status as HyCliStatus.Installed).metadata)
                errorCode = HyCliErrorCode.METADATA_ERROR
                withContext(Dispatchers.IO) { persistMetadata(entry.id, metadata) }
                return emit(HyCliInstallState.Installed(entry.id, metadata), 1f)
            } catch (exc: IOException) {
                if (exc is HyNpmInstallException && exc.code == HyNpmErrorCode.CANCELLED) {
                    return emit(HyCliInstallState.Cancelled(entry.id, "Downloading"))
                }
                return emit(HyCliInstallState.Failed(entry.id, HyCliError(errorCode, sanitizeOutput(exc.toString()))))
            }
        }

        val backend = when (val resolved = resolveLinuxBackend(entry, preferredBackend)) {
            is BackendResolution.Selected -> resolved.kind
            is BackendResolution.Failed -> {
                return emit(HyCliInstallState.Failed(entry.id, resolved.error))
            }
        }

        if (isCancelled()) {
            return emit(HyCliInstallState.Cancelled(entry.id, stage = "ResolvingBackend"))
        }

        // States: Downloading -> Installing
        val actionLabel = if (isUpgrade) "upgrade" else "install"
        when (entry.installMethod) {
            HyCliInstallMethod.Script -> {
                val downloadCmd = requireAllowlistedCommand(entry.staticDownloadCommand)
                    ?: return emit(
                        HyCliInstallState.Failed(
                            cliId = entry.id,
                            error = HyCliError(
                                code = HyCliErrorCode.DOWNLOAD_FAILED,
                                message = "Download command is not allowlisted for ${entry.id}",
                            ),
                        ),
                    )
                val installCmd = requireAllowlistedCommand(entry.staticInstallCommand)
                    ?: return emit(
                        HyCliInstallState.Failed(
                            cliId = entry.id,
                            error = HyCliError(
                                code = HyCliErrorCode.INSTALL_FAILED,
                                message = "Install command is not allowlisted for ${entry.id}",
                            ),
                        ),
                    )

                val downloadId = "hycli-download-${entry.id}-$actionLabel"
                emit(
                    HyCliInstallState.Downloading(
                        cliId = entry.id,
                        backend = backend,
                        detail = "Downloading ${entry.displayName} from ${entry.officialUrl}",
                    ),
                    0.35f,
                )

                val dlResult = router.execute(
                    HyExecRequest(
                        command = "sh",
                        args = listOf("-c", downloadCmd),
                        preferredBackend = backend,
                        allowFallback = false,
                        commandId = downloadId,
                        timeoutMs = commandTimeoutMs,
                    ),
                )
                if (isCancelled()) {
                    router.cancelActive(downloadId)
                    return emit(HyCliInstallState.Cancelled(entry.id, stage = "Downloading"))
                }
                if (dlResult.exitCode != 0 || dlResult.timedOut) {
                    val detail = if (dlResult.timedOut) {
                        "Download timed out for ${entry.id}"
                    } else {
                        sanitizeOutput(dlResult.stderr.ifBlank { "Download failed with exit code ${dlResult.exitCode}" })
                    }
                    return emit(
                        HyCliInstallState.Failed(
                            cliId = entry.id,
                            error = HyCliError(
                                code = HyCliErrorCode.DOWNLOAD_FAILED,
                                message = detail,
                                exitCode = dlResult.exitCode,
                            ),
                        ),
                    )
                }

                val installId = "hycli-install-${entry.id}-$actionLabel"
                emit(
                    HyCliInstallState.Installing(
                        cliId = entry.id,
                        backend = backend,
                        detail = "Installing ${entry.displayName} via ${backend.name}",
                    ),
                    0.7f,
                )
                if (isCancelled()) {
                    return emit(HyCliInstallState.Cancelled(entry.id, stage = "Installing"))
                }

                val installResult = router.execute(
                    HyExecRequest(
                        command = "sh",
                        args = listOf("-c", installCmd),
                        preferredBackend = backend,
                        allowFallback = false,
                        commandId = installId,
                        timeoutMs = commandTimeoutMs,
                    ),
                )
                if (isCancelled()) {
                    router.cancelActive(installId)
                    return emit(HyCliInstallState.Cancelled(entry.id, stage = "Installing"))
                }
                if (installResult.exitCode != 0 || installResult.timedOut) {
                    val detail = if (installResult.timedOut) {
                        "Install timed out for ${entry.id}"
                    } else {
                        sanitizeOutput(
                            installResult.stderr.ifBlank { "Install failed with exit code ${installResult.exitCode}" },
                        )
                    }
                    return emit(
                        HyCliInstallState.Failed(
                            cliId = entry.id,
                            error = HyCliError(
                                code = HyCliErrorCode.INSTALL_FAILED,
                                message = detail,
                                exitCode = installResult.exitCode,
                            ),
                        ),
                    )
                }
            }

            HyCliInstallMethod.Npm -> {
                val pkg = requireNotNull(entry.npmPackage)
                val packageSpec = if (isUpgrade) "$pkg@latest" else pkg
                val argv = buildList {
                    add("install")
                    add("-g")
                    add("--no-audit")
                    add("--no-fund")
                    if (resolvedRegistryUrl != null) {
                        add("--registry=$resolvedRegistryUrl")
                    }
                    add(packageSpec)
                }
                val npmCommandId = "hycli-npm-${entry.id}-$actionLabel"
                val registryDetail = resolvedRegistryUrl ?: "default npm registry"
                emit(
                    HyCliInstallState.Downloading(
                        cliId = entry.id,
                        backend = backend,
                        detail = "Fetching $packageSpec from $registryDetail",
                    ),
                    0.35f,
                )

                val npmResult = router.execute(
                    HyExecRequest(
                        command = "npm",
                        args = argv,
                        preferredBackend = backend,
                        allowFallback = false,
                        commandId = npmCommandId,
                        timeoutMs = commandTimeoutMs,
                    ),
                )
                if (isCancelled()) {
                    router.cancelActive(npmCommandId)
                    return emit(HyCliInstallState.Cancelled(entry.id, stage = "Downloading"))
                }
                if (npmResult.exitCode != 0 || npmResult.timedOut) {
                    val detail = if (npmResult.timedOut) {
                        "npm install timed out for ${entry.id}"
                    } else {
                        sanitizeOutput(
                            npmResult.stderr.ifBlank { "npm install failed with exit code ${npmResult.exitCode}" },
                        )
                    }
                    return emit(
                        HyCliInstallState.Failed(
                            cliId = entry.id,
                            error = HyCliError(
                                code = HyCliErrorCode.INSTALL_FAILED,
                                message = detail,
                                exitCode = npmResult.exitCode,
                            ),
                        ),
                    )
                }

                emit(
                    HyCliInstallState.Installing(
                        cliId = entry.id,
                        backend = backend,
                        detail = "Finalizing ${entry.displayName} via ${backend.name}",
                    ),
                    0.7f,
                )
                if (isCancelled()) {
                    return emit(HyCliInstallState.Cancelled(entry.id, stage = "Installing"))
                }
            }
        }

        // State: Verifying
        val verifyId = "hycli-verify-${entry.id}"
        emit(HyCliInstallState.Verifying(cliId = entry.id, backend = backend), 0.9f)
        if (isCancelled()) {
            return emit(HyCliInstallState.Cancelled(entry.id, stage = "Verifying"))
        }

        val verifyResult = router.execute(
            HyExecRequest(
                command = entry.binaryName,
                args = entry.versionArgs,
                preferredBackend = backend,
                allowFallback = false,
                commandId = verifyId,
                timeoutMs = verifyTimeoutMs,
            ),
        )
        if (isCancelled()) {
            router.cancelActive(verifyId)
            return emit(HyCliInstallState.Cancelled(entry.id, stage = "Verifying"))
        }
        if (verifyResult.exitCode != 0 || verifyResult.timedOut) {
            val detail = if (verifyResult.timedOut) {
                "Verification timed out for ${entry.id}"
            } else {
                sanitizeOutput(
                    verifyResult.stderr.ifBlank { "Verification failed with exit code ${verifyResult.exitCode}" },
                )
            }
            return emit(
                HyCliInstallState.Failed(
                    cliId = entry.id,
                    error = HyCliError(
                        code = HyCliErrorCode.VERIFICATION_FAILED,
                        message = detail,
                        exitCode = verifyResult.exitCode,
                    ),
                ),
            )
        }

        val version = parseVersion(verifyResult.stdout) ?: parseVersion(verifyResult.stderr) ?: "unknown"
        val metadata = HyCliInstallMetadata(
            version = version,
            backend = verifyResult.backendUsed,
            installedAtEpochMs = clockMs(),
            binaryName = entry.binaryName,
        )

        try {
            persistMetadata(entry.id, metadata)
        } catch (exc: IOException) {
            return emit(
                HyCliInstallState.Failed(
                    cliId = entry.id,
                    error = HyCliError(
                        code = HyCliErrorCode.METADATA_ERROR,
                        message = sanitizeOutput(exc.message ?: "Failed writing CLI metadata"),
                    ),
                ),
            )
        }

        // State: Installed
        return emit(HyCliInstallState.Installed(cliId = entry.id, metadata = metadata), 1.0f)
    }

    private suspend fun verifyNpm(
        entry: HyCliCatalogEntry,
        dir: File,
        js: File,
        packageVersion: String,
        installedAt: Long,
    ): HyCliStatus {
        if (js.extension !in setOf("js", "cjs", "mjs")) {
            return HyCliStatus.Error(entry.id, nativeRuntimeRequired(entry))
        }
        val version = if (nodeRunner == null) {
            sanitizeOutput(packageVersion)
        } else {
            // Verification is not an authenticated account session. Give each CLI a private probe HOME.
            val home = resolveAccountHome(File(metadataDir, "probe-homes"), entry.id, createIfMissing = true)
            if (!home.isDirectory) throw IOException("Cannot create verification HOME")
            // Optional clipboard dependencies reject Android during import, even for --version.
            val compatFile = File(home, "hy-node-compat.cjs")
            compatFile.writeText(
                """
                if (process.platform === "android") {
                  Object.defineProperty(process, "platform", { value: "linux", configurable: true });
                }
                """.trimIndent(),
            )
            val result = nodeRunner.run(
                args = listOf("--require", compatFile.absolutePath, js.absolutePath, "--version"),
                cwd = dir.absolutePath,
                env = mapOf("HOME" to home.absolutePath, "GEMINI_CLI_NO_RELAUNCH" to "1", "NO_COLOR" to "1"),
                timeoutMs = 20_000L,
            )
            val output = parseVersion(result.stdout)
            if (result.timedOut || result.exitCode != 0 || output == null) {
                val detail = sanitizeOutput(result.stderr).ifBlank { sanitizeOutput(result.stdout) }.take(240).ifBlank {
                    if (result.timedOut) "Node verification timed out" else "No valid version (exit=${result.exitCode})"
                }
                return HyCliStatus.Error(entry.id, HyCliError(HyCliErrorCode.VERIFICATION_FAILED, detail, result.exitCode))
            }
            output
        }
        val metadata = HyCliInstallMetadata(version, HyExecBackendKind.HyShell, installedAt, entry.binaryName)
        return HyCliStatus.Installed(entry.id, version, metadata.backend, metadata)
    }

    private fun useBridge(entry: HyCliCatalogEntry, preferred: HyExecBackendKind?) =
        linuxBridge != null && entry.runtimeKind == HyCliRuntimeKind.NativeLinuxTerminal &&
            (preferred == null || preferred == HyExecBackendKind.HyExtBridge)

    private suspend fun <T> viaBridge(
        entry: HyCliCatalogEntry,
        failed: (HyCliError) -> T,
        operation: (HyLinuxBridgeClient) -> T,
    ): T = withContext(Dispatchers.IO) {
        val client = requireNotNull(linuxBridge)
        try {
            if (client.endpoint() == null || !client.health().ok) failed(nativeRuntimeRequired(entry))
            else operation(client)
        } catch (_: java.nio.file.FileSystemException) {
            failed(HyCliError(HyCliErrorCode.METADATA_ERROR, "Linux bridge metadata I/O"))
        } catch (_: IOException) {
            failed(nativeRuntimeRequired(entry))
        }
    }

    private fun recordBridgeVersion(entry: HyCliCatalogEntry, version: String, installedAt: Long) =
        HyCliInstallMetadata(version, HyExecBackendKind.HyExtBridge, installedAt, entry.binaryName)
            .also { persistMetadata(entry.id, it) }

    private fun nativeRuntimeRequired(entry: HyCliCatalogEntry) = HyCliError(
        HyCliErrorCode.MISSING_RUNTIME,
        "NATIVE_LINUX_TERMINAL_REQUIRED: ${entry.displayName}. Connect the Linux bridge.",
    )

    private suspend fun resolveLinuxBackend(
        entry: HyCliCatalogEntry,
        preferredBackend: HyExecBackendKind?,
    ): BackendResolution {
        if (preferredBackend != null &&
            preferredBackend != HyExecBackendKind.HyVm &&
            preferredBackend != HyExecBackendKind.HyExtBridge
        ) {
            return BackendResolution.Failed(
                HyCliError(
                    code = HyCliErrorCode.UNSUPPORTED_BACKEND,
                    message = "Backend '${preferredBackend.name}' does not support Linux CLI installation. " +
                        "Use HyVm or HyExtBridge.",
                ),
            )
        }

        if (entry.runtimeKind == HyCliRuntimeKind.NativeLinuxTerminal) {
            if (vmSupportsNativeLinuxClis && router.probe(HyExecBackendKind.HyVm) is HyBackendStatus.Available) {
                return BackendResolution.Selected(HyExecBackendKind.HyVm)
            }
            return BackendResolution.Failed(nativeRuntimeRequired(entry))
        }

        val candidates = if (preferredBackend == HyExecBackendKind.HyExtBridge) {
            listOf(HyExecBackendKind.HyExtBridge, HyExecBackendKind.HyVm)
        } else {
            listOf(HyExecBackendKind.HyVm, HyExecBackendKind.HyExtBridge)
        }

        for (candidate in candidates) {
            val status = router.probe(candidate)
            if (status is HyBackendStatus.Available) {
                return BackendResolution.Selected(candidate)
            }
        }

        return BackendResolution.Failed(
            HyCliError(
                code = HyCliErrorCode.MISSING_RUNTIME,
                message = MISSING_RUNTIME_MESSAGE,
            ),
        )
    }

    private fun resolveValidatedRegistryUrl(mirrorConfig: HyCliMirrorConfig): String? {
        val custom = mirrorConfig.customRegistryUrl?.trim()
        if (!custom.isNullOrEmpty()) {
            return validateHttpsUrl(custom).toString().trimEnd('/')
        }
        if (mirrorConfig.preferChinaMirror) {
            return validateHttpsUrl(HyCliCatalog.DEFAULT_CHINA_NPM_REGISTRY).toString().trimEnd('/')
        }
        return null
    }

    private fun requireAllowlistedCommand(command: String?): String? {
        if (command.isNullOrBlank()) return null
        return if (command in HyCliCatalog.allowedStaticCommands()) command else null
    }

    private fun persistMetadata(cliId: String, metadata: HyCliInstallMetadata) {
        val target = metadataFileFor(cliId)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val bytes = encodeMetadataJson(metadata).toByteArray(Charsets.UTF_8)
        target.parentFile?.mkdirs()
        FileOutputStream(tmp, false).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        atomicMove(tmp, target)
    }

    private fun deleteMetadata(cliId: String) {
        val target = runCatching { metadataFileFor(cliId) }.getOrNull() ?: return
        if (target.exists()) {
            target.delete()
        }
    }

    private fun metadataFileFor(cliId: String): File {
        val validId = validateCliId(cliId)
        val canonicalRoot = ensureMetadataDir()
        val candidate = File(canonicalRoot, "$validId.json").canonicalFile
        val rootPath = canonicalRoot.toPath().normalize()
        val candidatePath = candidate.toPath().normalize()
        require(candidatePath.startsWith(rootPath) && candidatePath != rootPath) {
            "CLI metadata path escapes metadataDir"
        }
        return candidate
    }

    private fun ensureMetadataDir(): File {
        if (!metadataDir.exists()) {
            metadataDir.mkdirs()
        }
        return metadataDir.canonicalFile
    }

    private sealed interface BackendResolution {
        data class Selected(val kind: HyExecBackendKind) : BackendResolution
        data class Failed(val error: HyCliError) : BackendResolution
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS: Long = 180_000L
        const val DEFAULT_VERIFY_TIMEOUT_MS: Long = 15_000L
        const val MAX_DETAIL_CHARS: Int = 512
        const val MISSING_RUNTIME_MESSAGE: String =
            "No Linux execution backend is ready. Install HyRuntime (HyVm) or enable HyExtBridge to install CLIs."

        private val CLI_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
        private val ACCOUNT_ID_REGEX = Regex("^[a-zA-Z0-9._-]{1,64}$")
        private val FORBIDDEN_URL_CHARS = setOf(
            '\'', '"', '`', '$', ';', '|', '&', '<', '>', '(', ')', '{', '}', '\\', '\u0000',
        )
        private val SECRET_REDACTION_PATTERNS = listOf(
            Regex("""(?i)\b(bearer)\s+[A-Za-z0-9._~+/=-]+"""),
            Regex("""\b(sk-[A-Za-z0-9_-]{8,})\b"""),
            Regex("""\b(AIza[0-9A-Za-z_-]{16,})\b"""),
            Regex("""\b(gh[pousr]_[A-Za-z0-9]{16,})\b"""),
            Regex("""\b(npm_[A-Za-z0-9]{16,})\b"""),
            Regex("""(?i)\b(api[_-]?key|token|secret|password|authorization)\s*[:=]\s*[^\s"']+"""),
            Regex("""https://[^/\s:@]+:[^/\s@]+@"""),
        )

        /**
         * Resolves an isolated per-account `HOME` directory under [baseDir], strictly rejecting
         * invalid characters outside `[a-zA-Z0-9._-]`, dot segments, and canonical path escapes.
         */
        fun resolveAccountHome(
            baseDir: File,
            accountId: String,
            createIfMissing: Boolean = false,
        ): File {
            val validId = validateAccountId(accountId)
            val canonicalBase = baseDir.canonicalFile
            val candidate = File(canonicalBase, validId).canonicalFile
            val basePath = canonicalBase.toPath().normalize()
            val candidatePath = candidate.toPath().normalize()
            require(candidatePath.startsWith(basePath) && candidatePath != basePath) {
                "Account HOME path escapes baseDir for account '$validId'"
            }
            if (createIfMissing && !candidate.exists()) {
                candidate.mkdirs()
            }
            return candidate
        }

        /**
         * Strictly validates an account identifier against `[a-zA-Z0-9._-]` (1..64 chars)
         * and rejects traversal segments (`.`, `..`, or embedded `..`).
         */
        fun validateAccountId(accountId: String): String {
            require(accountId.isNotEmpty()) { "accountId must not be empty" }
            require(ACCOUNT_ID_REGEX.matches(accountId)) {
                "accountId must match [a-zA-Z0-9._-]{1,64}"
            }
            require(accountId != "." && accountId != ".." && !accountId.contains("..")) {
                "accountId must not contain traversal segments"
            }
            return accountId
        }

        /**
         * Validates a catalog CLI identifier.
         */
        fun validateCliId(cliId: String): String {
            require(CLI_ID_REGEX.matches(cliId)) {
                "cliId must match [a-z0-9][a-z0-9_-]{0,31}"
            }
            return cliId
        }

        /**
         * Strictly enforces HTTPS-only URLs with no embedded credentials, no path traversal
         * (raw or percent-encoded), and no shell metacharacters or control characters.
         */
        fun validateHttpsUrl(rawUrl: String): URI {
            val trimmed = rawUrl.trim()
            require(trimmed.isNotEmpty()) { "URL must not be blank" }
            require(trimmed.none { it <= ' ' || it == '\u007F' || it in FORBIDDEN_URL_CHARS }) {
                "URL contains forbidden whitespace, control, or shell characters"
            }
            val uri = try {
                URI(trimmed)
            } catch (exc: Exception) {
                throw IllegalArgumentException("Malformed URL: ${exc.message}", exc)
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("URL missing scheme")
            require(scheme == "https") {
                "Only HTTPS URLs are allowed (got '$scheme')"
            }
            val host = uri.host?.lowercase(Locale.ROOT)
            require(!host.isNullOrBlank()) { "URL missing host" }
            require(uri.rawUserInfo == null) { "URL must not embed credentials" }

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

        /**
         * Redacts potential credentials/tokens, strips control characters, and caps length.
         */
        fun sanitizeOutput(raw: String, maxChars: Int = MAX_DETAIL_CHARS): String {
            var sanitized = raw
                .replace('\r', ' ')
                .replace('\n', ' ')
                .filter { it == '\t' || it >= ' ' }
                .trim()
            for (pattern in SECRET_REDACTION_PATTERNS) {
                sanitized = pattern.replace(sanitized) { match ->
                    if (match.value.startsWith("https://", ignoreCase = true)) {
                        "https://[REDACTED]@"
                    } else {
                        "[REDACTED]"
                    }
                }
            }
            if (sanitized.length > maxChars) {
                return sanitized.take(maxChars)
            }
            return sanitized
        }

        /**
         * Extracts a clean, redacted version string from `--version` stdout/stderr.
         */
        fun parseVersion(output: String): String? {
            val firstLine = output.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: return null
            val clean = sanitizeOutput(firstLine, maxChars = 128)
            return clean.ifBlank { null }
        }

        internal fun encodeMetadataJson(metadata: HyCliInstallMetadata): String = buildString {
            append("{\n")
            append("  \"version\": \"").append(escapeJson(metadata.version)).append("\",\n")
            append("  \"backend\": \"").append(escapeJson(metadata.backend.name)).append("\",\n")
            append("  \"installedAtEpochMs\": ").append(metadata.installedAtEpochMs).append(",\n")
            append("  \"binaryName\": \"").append(escapeJson(metadata.binaryName)).append("\"\n")
            append("}\n")
        }

        internal fun decodeMetadataJson(raw: String): HyCliInstallMetadata {
            val map = HyCliJsonParser(raw).parseObject()
            val backendName = map.requireString("backend")
            val backend = HyExecBackendKind.entries.firstOrNull { it.name == backendName }
                ?: throw IllegalArgumentException("Unknown backend '$backendName'")
            return HyCliInstallMetadata(
                version = map.requireString("version"),
                backend = backend,
                installedAtEpochMs = map.requireLong("installedAtEpochMs"),
                binaryName = map.requireString("binaryName"),
            )
        }

        internal fun escapeJson(value: String): String = buildString(value.length + 4) {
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

        private fun Map<String, Any>.requireString(key: String): String =
            (this[key] as? String) ?: throw IllegalArgumentException("Missing string field '$key'")

        private fun Map<String, Any>.requireLong(key: String): Long =
            (this[key] as? Long) ?: throw IllegalArgumentException("Missing long field '$key'")
    }
}

internal class HyCliJsonParser(private val input: String) {
    private var idx = 0

    fun parseObject(): Map<String, Any> = readObject(0).also { ensureEof() }

    private fun readObject(depth: Int): Map<String, Any> {
        require(depth <= 4)
        val result = LinkedHashMap<String, Any>()
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            idx++
            skipWhitespace()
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
                '{' -> readObject(depth + 1)
                't' -> true.also { "true".forEach(::expect) }
                'f' -> false.also { "false".forEach(::expect) }
                'n' -> Unit.also { "null".forEach(::expect) }
                '-', in '0'..'9' -> parseLong()
                else -> throw IllegalArgumentException("Unsupported JSON value at index $idx")
            }
            require(result.put(key, value) == null) { "Duplicate JSON field" }
            skipWhitespace()
            when (peek()) {
                ',' -> idx++
                '}' -> {
                    idx++
                    skipWhitespace()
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
                else -> {
                    require(ch >= ' ') { "Unescaped JSON control character" }
                    out.append(ch)
                }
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
