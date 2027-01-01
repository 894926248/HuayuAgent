package com.huayu.agent.platform.exec

import android.content.Context
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.file.Files

/**
 * Built-in `RustNative` tool execution hook bound during runtime wiring (zero `.so`
 * compile dependency in `platform-termux`).
 */
interface HyNativeToolRunner {
    val availableTools: Set<String>
    suspend fun execute(request: HyExecRequest): HyExecResult
    fun cancelActive(commandId: String? = null)
}

/**
 * Structured outcome produced by [HyShellBackend.validateRequest].
 */
sealed interface HyShellValidation {
    data object Valid : HyShellValidation
    data class Rejected(val reasonCode: String) : HyShellValidation
}

/**
 * `HyShell` backend combining built-in `RustNative` commands with permissive `.so`
 * tool binaries packaged inside `applicationInfo.nativeLibraryDir`.
 *
 * Strictly enforces argv-only execution semantics (no shell interpreters, no shell strings),
 * NUL/size caps, and canonical path containment inside `nativeLibraryDir` to block
 * path traversal (`..`), NUL bytes, and symlink escapes.
 */
class HyShellBackend(
    private val nativeLibraryDir: File?,
    private val nativeToolRunner: HyNativeToolRunner? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : HyExecBackend {

    constructor(
        context: Context,
        nativeToolRunner: HyNativeToolRunner? = null,
    ) : this(
        nativeLibraryDir = context.applicationInfo?.nativeLibraryDir?.let(::File),
        nativeToolRunner = nativeToolRunner,
    )

    override val kind: HyExecBackendKind = HyExecBackendKind.HyShell

    override suspend fun probeStatus(): HyBackendStatus {
        val nativeCount = nativeToolRunner?.availableTools?.size ?: 0
        val soTools = listBundledSoTools()
        return if (nativeCount > 0 || soTools.isNotEmpty()) {
            HyBackendStatus.Available(
                version = "hyshell/1",
                detail = "rustNative=$nativeCount,soTools=${soTools.size}",
            )
        } else {
            HyBackendStatus.Unavailable("HYSHELL_NO_TOOLS_REGISTERED")
        }
    }

    /**
     * Validates command identifier, working directory, and argv array bounds without invoking a shell.
     */
    fun validateRequest(request: HyExecRequest): HyShellValidation {
        val command = request.command
        if (command.contains('\u0000') ||
            command.contains("..") ||
            command.contains('/') ||
            command.contains('\\') ||
            command.contains('\r') ||
            command.contains('\n')
        ) {
            return HyShellValidation.Rejected(REASON_PATH_REJECTED)
        }
        if (!SAFE_COMMAND_REGEX.matches(command)) {
            return HyShellValidation.Rejected(REASON_COMMAND_REJECTED)
        }
        if (command.lowercase() in BLOCKED_SHELL_INTERPRETERS) {
            return HyShellValidation.Rejected(REASON_SHELL_INTERPRETER_BLOCKED)
        }

        val workDir = request.workingDir
        if (workDir != null) {
            if (workDir.contains('\u0000') ||
                workDir.contains('\r') ||
                workDir.contains('\n') ||
                workDir.contains('\\') ||
                workDir.split('/').any { it == ".." }
            ) {
                return HyShellValidation.Rejected(REASON_WORKDIR_REJECTED)
            }
        }

        if (request.args.size > MAX_ARGS) {
            return HyShellValidation.Rejected(REASON_ARGV_LIMIT_EXCEEDED)
        }

        var totalBytes = command.toByteArray(Charsets.UTF_8).size
        for (arg in request.args) {
            if (arg.contains('\u0000')) {
                return HyShellValidation.Rejected(REASON_ARG_REJECTED)
            }
            val argBytes = arg.toByteArray(Charsets.UTF_8).size
            if (argBytes > MAX_ARG_BYTES) {
                return HyShellValidation.Rejected(REASON_ARGV_LIMIT_EXCEEDED)
            }
            totalBytes += argBytes
            if (totalBytes > MAX_TOTAL_ARGV_BYTES) {
                return HyShellValidation.Rejected(REASON_ARGV_LIMIT_EXCEEDED)
            }
        }

        return HyShellValidation.Valid
    }

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        when (val validation = validateRequest(request)) {
            is HyShellValidation.Rejected -> {
                return HyExecResult(
                    backendUsed = kind,
                    exitCode = 126,
                    stdout = "",
                    stderr = validation.reasonCode,
                    truncated = false,
                    timedOut = false,
                    durationMs = elapsed(startMs),
                )
            }
            HyShellValidation.Valid -> Unit
        }

        if (nativeToolRunner != null && request.command in nativeToolRunner.availableTools) {
            return try {
                nativeToolRunner.execute(request)
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                HyExecResult(
                    backendUsed = kind,
                    exitCode = 126,
                    stdout = "",
                    stderr = "HYSHELL_EXEC_ERROR",
                    truncated = false,
                    timedOut = false,
                    durationMs = elapsed(startMs),
                )
            }
        }

        val resolvedBinary = resolveSafeNativeLibraryBinary(request.command)
            ?: return HyExecResult(
                backendUsed = kind,
                exitCode = 127,
                stdout = "",
                stderr = "HYSHELL_TOOL_NOT_FOUND",
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )

        return HyExecResult(
            backendUsed = kind,
            exitCode = 126,
            stdout = "",
            stderr = "HYSHELL_RUNNER_UNBOUND:${resolvedBinary.name}",
            truncated = false,
            timedOut = false,
            durationMs = elapsed(startMs),
        )
    }

    override fun cancelActive(commandId: String?) {
        nativeToolRunner?.cancelActive(commandId)
    }

    /**
     * Discovers permissive `libhytool_*.so` binaries contained directly within [nativeLibraryDir],
     * skipping symlinks and traversal escapes.
     */
    fun listBundledSoTools(): List<String> {
        val root = nativeLibraryDir?.takeIf { it.isDirectory } ?: return emptyList()
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return emptyList()
        return root.listFiles()
            ?.asSequence()
            ?.filter { file ->
                file.isFile &&
                    !isSymbolicLink(file) &&
                    SAFE_COMMAND_REGEX.matches(file.name) &&
                    file.name.startsWith(TOOL_SO_PREFIX) &&
                    file.name.endsWith(TOOL_SO_SUFFIX) &&
                    isContainedWithin(canonicalRoot, file)
            }
            ?.map { it.name }
            ?.sorted()
            ?.toList()
            ?: emptyList()
    }

    /**
     * Resolves a tool filename inside [nativeLibraryDir] while rejecting traversal or symlink escape.
     */
    fun resolveSafeNativeLibraryBinary(toolName: String): File? {
        if (toolName.contains('\u0000') ||
            toolName.contains("..") ||
            toolName.contains('/') ||
            toolName.contains('\\') ||
            !SAFE_COMMAND_REGEX.matches(toolName) ||
            !toolName.endsWith(TOOL_SO_SUFFIX)
        ) {
            return null
        }
        val root = nativeLibraryDir?.takeIf { it.isDirectory } ?: return null
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val candidate = File(root, toolName)
        if (!candidate.isFile || isSymbolicLink(candidate)) return null
        return if (isContainedWithin(canonicalRoot, candidate)) {
            runCatching { candidate.canonicalFile }.getOrNull()
        } else {
            null
        }
    }

    private fun isSymbolicLink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    private fun isContainedWithin(canonicalRoot: File, candidate: File): Boolean {
        val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
        val rootPath = canonicalRoot.toPath().normalize()
        val candidatePath = canonicalCandidate.toPath().normalize()
        return candidatePath.startsWith(rootPath) && candidatePath != rootPath
    }

    private fun elapsed(startMs: Long): Long = (clockMs() - startMs).coerceAtLeast(0L)

    companion object {
        const val TOOL_SO_PREFIX: String = "libhytool_"
        const val TOOL_SO_SUFFIX: String = ".so"

        const val MAX_ARGS: Int = 128
        const val MAX_ARG_BYTES: Int = 16 * 1024
        const val MAX_TOTAL_ARGV_BYTES: Int = 64 * 1024

        const val REASON_PATH_REJECTED: String = "HYSHELL_PATH_REJECTED"
        const val REASON_COMMAND_REJECTED: String = "HYSHELL_COMMAND_REJECTED"
        const val REASON_SHELL_INTERPRETER_BLOCKED: String = "HYSHELL_SHELL_INTERPRETER_BLOCKED"
        const val REASON_WORKDIR_REJECTED: String = "HYSHELL_WORKDIR_REJECTED"
        const val REASON_ARG_REJECTED: String = "HYSHELL_ARG_REJECTED"
        const val REASON_ARGV_LIMIT_EXCEEDED: String = "HYSHELL_ARGV_LIMIT_EXCEEDED"

        private val SAFE_COMMAND_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        private val BLOCKED_SHELL_INTERPRETERS: Set<String> = setOf(
            "sh",
            "bash",
            "ash",
            "dash",
            "zsh",
            "csh",
            "tcsh",
            "ksh",
            "fish",
            "cmd",
            "cmd.exe",
            "powershell",
            "powershell.exe",
            "pwsh",
            "pwsh.exe",
            "eval",
            "exec",
            "su",
            "sudo",
        )
    }
}
