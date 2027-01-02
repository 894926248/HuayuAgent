package com.huayu.agent.platform.exec

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class HyCliPromptResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val accountId: String,
    val rotatedFromAccountId: String? = null,
)

/** Only installed catalog entries can supply code. Credentials never enter argv or the shim. */
class HyCliSessionRunner internal constructor(
    private val accounts: HyCliAccountStore,
    private val node: HyNodeRunner,
    private val resolveEntry: (String) -> File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(accounts: HyCliAccountStore, node: HyNodeRunner, npm: HyNpmRegistryInstaller) :
        this(accounts, node, { cliId ->
            val entry = requireNotNull(HyCliCatalog.findById(cliId))
            require(entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode)
            val pkg = requireNotNull(entry.npmPackage)
            val metadata = checkNotNull(npm.loadInstalledMetadata(pkg)) { "CLI not installed" }
            val dir = npm.resolveInstallDir(pkg)
            val js = File(dir, metadata.entryJsRelativePath).canonicalFile
            check(metadata.packageName == pkg && js.toPath().startsWith(dir.toPath()) && js.isFile &&
                js.extension in setOf("js", "mjs", "cjs")) { "Invalid CLI entry" }
            js
        })

    private val sessions = Mutex()
    private val quota = Regex(
        """(?i)\b(?:HTTP(?:/\d(?:\.\d)?)?(?:\s+(?:status|error))?\s*[:=]?\s*429|429\s+too many requests|RESOURCE_EXHAUSTED|quota\s+exceeded)\b|["'](?:code|status)["']\s*:\s*429\b""",
    )

    suspend fun runPrompt(
        cliId: String, prompt: String, timeoutMs: Long, model: String? = null,
    ): HyCliPromptResult = withContext(Dispatchers.IO) {
        require(prompt.isNotBlank() && '\u0000' !in prompt && timeoutMs > 0)
        sessions.withLock {
            val js = resolveEntry(cliId)
            val first = checkNotNull(accounts.list(cliId).singleOrNull { it.active }) { "No active CLI account" }
            val modelArgs = if (model == null || model == "gemini-cli-auto") emptyList() else {
                require(cliId == "gemini" && model.isNotBlank() && !model.startsWith('-'))
                listOf("-m", model)
            }
            val (result, retry) = attempt(first, js, prompt, modelArgs, timeoutMs, true)
            if (retry == null) result else attempt(retry, js, prompt, modelArgs, timeoutMs, false)
                .first.copy(rotatedFromAccountId = first.id)
        }
    }

    private suspend fun attempt(
        account: AccountRecord, js: File, prompt: String, modelArgs: List<String>, timeoutMs: Long, allowRetry: Boolean,
    ): Pair<HyCliPromptResult, AccountRecord?> {
        val home = account.isolatedHomeDir
        val gemini = account.cliId == "gemini"
        val keyName = when (account.cliId) {
            "gemini" -> "GEMINI_API_KEY"
            "codex" -> "CODEX_API_KEY"
            else -> error("Unsupported embedded CLI")
        }
        val key = accounts.acquire(account)
        try {
            if (gemini) seedTrustedFolder(home)
            // Replace rather than follow any file left in HOME by the previous session.
            val shim = File(home, "hy-node-compat.cjs")
            Files.deleteIfExists(shim.toPath())
            Files.write(shim.toPath(), COMPAT.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
            val args = listOf("--require", shim.path, js.path) +
                if (gemini) modelArgs + "--prompt=$prompt" else listOf("exec", "--skip-git-repo-check", "--", prompt)
            val env = mutableMapOf("HOME" to home.path, "NO_COLOR" to "1")
            if (gemini) env["GEMINI_CLI_NO_RELAUNCH"] = "1"
            if (key != null) env[keyName] = key
            val raw = try {
                node.run(args, home.path, env, timeoutMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The runtime exception and its cause may contain the entire environment.
                throw IllegalStateException("Embedded CLI execution failed")
            }
            fun redact(text: String) = if (key == null) text else text.replace(key, "[REDACTED]")
            // OAuth credentials are managed by the CLI, not available for exact key replacement.
            val stderr = redact(raw.stderr)
            val diagnostic = if (!gemini) stderr else stderr.lineSequence().joinToString("\n") { line ->
                if (sensitiveDiagnostic.containsMatchIn(line)) "[REDACTED]" else line
            }
            val result = HyCliPromptResult(raw.exitCode, redact(raw.stdout), diagnostic, account.id)
            val limited = !raw.timedOut && raw.exitCode != 0 &&
                (quota.containsMatchIn(stderr) || quota.containsMatchIn(result.stdout))
            val next = when {
                !limited -> null
                allowRetry -> accounts.markRateLimitedAndRotate(account.cliId, account.id, COOLDOWN_MS, clock())
                else -> accounts.rateLimited(account.cliId, account.id, COOLDOWN_MS, clock(), rotate = false)
            }
            return result to next
        } finally {
            accounts.release(account.id)
        }
    }

    private fun seedTrustedFolder(home: File) {
        val directory = File(home.canonicalFile, ".gemini")
        Files.createDirectories(directory.toPath())
        check(directory.canonicalFile == directory) { "Invalid Gemini configuration directory" }
        val trust = directory.toPath().resolve("trustedFolders.json")
        val path = home.canonicalPath
        require(path.none { it < ' ' })
        val escaped = path.replace("\\", "\\\\").replace("\"", "\\\"")
        try {
            Files.write(trust, """{"$escaped":"TRUST_FOLDER"}""".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
        } catch (exists: java.nio.file.FileAlreadyExistsException) {
            // Preserve existing decisions, including explicit distrust. Never follow a link.
            if (!Files.isRegularFile(trust, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw exists
        }
    }

    private companion object {
        val sensitiveDiagnostic = Regex(
            """(?i)bearer\s|(?:access|refresh|id)[_-]?token|client_secret|[?&](?:code|key|token)=|ya29\.|1//|AIza[\w-]{20,}""",
        )
        const val COOLDOWN_MS = 60_000L
        // Mask normal console output before the Node bridge captures it, then redact again after IPC.
        val COMPAT = """
            if (process.platform === 'android') {
              Object.defineProperty(process, 'platform', { value: 'linux', configurable: true });
            }
            const key = process.env.GEMINI_API_KEY || process.env.CODEX_API_KEY;
            if (key) for (const stream of [process.stdout, process.stderr]) {
              const write = stream.write.bind(stream);
              stream.write = (chunk, ...args) => {
                const text = chunk.toString();
                return write(text.includes(key) ? text.replaceAll(key, '[REDACTED]') : chunk, ...args);
              };
            }
        """.trimIndent()
    }
}
