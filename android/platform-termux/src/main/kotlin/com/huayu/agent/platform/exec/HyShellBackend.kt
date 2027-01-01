package com.huayu.agent.platform.exec

import android.content.Context
import java.io.File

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
 * `HyShell` backend combining built-in `RustNative` commands with permissive `.so`
 * tool binaries packaged inside `applicationInfo.nativeLibraryDir`.
 *
 * Strictly validates canonical path containment inside `nativeLibraryDir` to block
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

    override suspend fun execute(request: HyExecRequest): HyExecResult {
        val startMs = clockMs()
        if (request.command.contains('\u0000') || request.command.contains("..")) {
            return HyExecResult(
                backendUsed = kind,
                exitCode = 126,
                stdout = "",
                stderr = "HYSHELL_PATH_REJECTED",
                truncated = false,
                timedOut = false,
                durationMs = elapsed(startMs),
            )
        }

        if (nativeToolRunner != null && request.command in nativeToolRunner.availableTools) {
            return nativeToolRunner.execute(request)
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
     * Discovers permissive `libhytool_*.so` binaries contained directly within [nativeLibraryDir].
     */
    fun listBundledSoTools(): List<String> {
        val root = nativeLibraryDir?.takeIf { it.isDirectory } ?: return emptyList()
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return emptyList()
        return root.listFiles()
            ?.asSequence()
            ?.filter { file ->
                file.isFile &&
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
        if (toolName.isBlank() || toolName.contains('/') || toolName.contains('\\') || toolName.contains('\u0000')) {
            return null
        }
        val root = nativeLibraryDir?.takeIf { it.isDirectory } ?: return null
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val candidate = File(root, toolName)
        if (!candidate.isFile || !candidate.name.endsWith(TOOL_SO_SUFFIX)) return null
        return if (isContainedWithin(canonicalRoot, candidate)) {
            runCatching { candidate.canonicalFile }.getOrNull()
        } else {
            null
        }
    }

    private fun isContainedWithin(canonicalRoot: File, candidate: File): Boolean {
        val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
        val rootPath = canonicalRoot.toPath()
        val candidatePath = canonicalCandidate.toPath()
        return candidatePath.startsWith(rootPath) && candidatePath != rootPath
    }

    private fun elapsed(startMs: Long): Long = (clockMs() - startMs).coerceAtLeast(0L)

    companion object {
        const val TOOL_SO_PREFIX: String = "libhytool_"
        const val TOOL_SO_SUFFIX: String = ".so"
    }
}
