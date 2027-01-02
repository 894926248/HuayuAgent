package com.huayu.agent.platform.exec

import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

class HyGeminiOAuthManager internal constructor(
    private val store: HyCliAccountStore,
    private val node: HyNodeRunner,
    private val installedEntry: () -> File,
) {
    constructor(store: HyCliAccountStore, node: HyNodeRunner, npm: HyNpmRegistryInstaller) : this(store, node, {
        val pkg = requireNotNull(HyCliCatalog.findById("gemini")?.npmPackage)
        val metadata = checkNotNull(npm.loadInstalledMetadata(pkg))
        val dir = npm.resolveInstallDir(pkg).canonicalFile
        val js = File(dir, metadata.entryJsRelativePath).canonicalFile
        check(metadata.packageName == pkg && js.toPath().startsWith(dir.toPath()) && js.isFile &&
            js.extension in setOf("js", "mjs", "cjs"))
        js
    })

    sealed interface State {
        data object Idle : State
        data object Preparing : State
        class WaitingBrowserAuth(val authUrl: String, val accountId: String, val isolatedHome: File) : State
        data object Verifying : State
        data class SignedIn(val account: AccountRecord) : State
        data class Failed(val redactedMessage: String) : State
    }

    private val status = MutableStateFlow<State>(State.Idle)
    val state = status.asStateFlow()
    private var running: Job? = null

    @Synchronized fun cancel() { running?.cancel() }
    @Synchronized fun reset() {
        cancel()
        status.value = State.Idle
    }

    suspend fun signIn(label: String) = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext().job
        synchronized(this@HyGeminiOAuthManager) {
            check(running == null)
            running = job
            status.value = State.Preparing
        }
        try {
            val entry = installedEntry()
            val home = store.prepareGeminiHome()
            var committed = false
            try {
                seedSettings(home)
                val shim = File(home, "hy-node-oauth-bridge.cjs")
                val relay = File(home, ".hy-google-url")
                val result = try {
                    shim.writeText(BRIDGE)
                    runCli(home, shim, entry, relay)
                } finally {
                    Files.deleteIfExists(relay.toPath())
                    Files.deleteIfExists(File("${relay.path}.tmp").toPath())
                    Files.deleteIfExists(shim.toPath())
                }
                status.value = State.Verifying
                synchronized(this@HyGeminiOAuthManager) {
                    job.ensureActive()
                    val hasCredentials = store.hasGeminiCredentials(home) &&
                        listOf("oauth_creds.json", "google_accounts.json").any { name ->
                            val path = File(home, ".gemini/$name").toPath()
                            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) > 0
                        }
                    status.value = if (hasCredentials) {
                        val account = store.finishGeminiLogin(home, label)
                        committed = true
                        if (!account.active) store.setActive(account.id)
                        State.SignedIn(account.copy(active = true))
                    } else State.Failed(exitDiagnostic(result))
                }
            } finally {
                if (!committed) store.deleteHome(home)
            }
        } catch (cancelled: CancellationException) {
            status.value = State.Idle
            throw cancelled
        } catch (_: Exception) {
            status.value = State.Failed("OAUTH_LOGIN_FAILED")
        } finally {
            synchronized(this@HyGeminiOAuthManager) { running = null }
        }
    }

    // Keep child failures inside the redaction boundary and join the VM before deleting its HOME.
    private suspend fun runCli(home: File, shim: File, entry: File, relay: File): HyNodeResult = coroutineScope {
        val process = async {
            node.run(listOf("--require", shim.absolutePath, entry.absolutePath, "-p", "ping"), home.absolutePath,
                mapOf("HOME" to home.absolutePath, "NO_COLOR" to "1", "GEMINI_CLI_NO_RELAUNCH" to "1",
                    // Gemini checks for a display on Linux; Android handles the browser launch.
                    "DISPLAY" to ":0", "HY_OAUTH_URL_FILE" to relay.absolutePath), timeoutMs = 180_000L, keepAliveForeground = true)
        }
        // Never open a stale URL from the final transcript after the loopback server has exited.
        while (!process.isCompleted) {
            if (relay.isFile) {
                val url = relay.readText()
                require(extractAuthorizationUrl(url) == url)
                status.value = State.WaitingBrowserAuth(url, home.name, home)
                break
            }
            delay(250)
        }
        process.await()
    }

    companion object {
        internal fun seedSettings(home: File) {
            val config = Files.createDirectories(File(home, ".gemini").toPath()).resolve("settings.json")
            if (Files.notExists(config)) {
                val settings = """{"security":{"auth":{"selectedType":"oauth-personal"}},"selectedAuthType":"oauth-personal"}"""
                Files.write(config, settings.toByteArray(), StandardOpenOption.CREATE_NEW)
            }
        }

        // Only fixed diagnostic identifiers may cross the CLI output boundary.
        private fun exitDiagnostic(result: HyNodeResult): String {
            val reason = when {
                result.timedOut -> "TIMEOUT"
                result.exitCode == 127 -> "RUNTIME_UNAVAILABLE"
                else -> Regex("""\b(ENOENT|EACCES|EADDRINUSE|ENOTFOUND|ECONNREFUSED|ETIMEDOUT|MODULE_NOT_FOUND|invalid_grant|access_denied)\b""")
                    .find(result.stderr)?.value
            }
            return listOfNotNull("exit=${result.exitCode}", reason).joinToString(", ")
        }
        private val urls = Regex("""(?<![\w:/=])https?://[^\s<>"'\p{Cntrl}]+""", RegexOption.IGNORE_CASE)
        fun extractAuthorizationUrl(output: String): String? = urls.findAll(output).firstNotNullOfOrNull { match ->
            val uri = try { URI(match.value) } catch (_: URISyntaxException) { return@firstNotNullOfOrNull null }
            match.value.takeIf {
                uri.scheme.equals("https", true) && uri.rawAuthority.equals("accounts.google.com", true) &&
                    uri.rawPath in setOf("/o/oauth2/auth", "/o/oauth2/v2/auth") && !uri.rawQuery.isNullOrEmpty() &&
                    uri.rawFragment == null && uri.query.split('&').none { param ->
                        param.substringBefore('=').lowercase() in setOf("access_token", "refresh_token", "id_token", "code", "client_secret", "key")
                    }
            }
        }

        // Only the official CLI performs OAuth. No callback codes or stdio transcripts are imported.
        internal val BRIDGE = """
            Object.defineProperty(process, 'platform', {value:'linux', configurable:true});
            delete process.env.GEMINI_API_KEY;
            delete process.env.GOOGLE_API_KEY;
            const fs = require('node:fs');
            const path = process.env.HY_OAUTH_URL_FILE;
            function relay(text) {
              const match = text.match(/(?<![\w:/=])https:\/\/accounts\.google\.com\/o\/oauth2\/(?:v2\/)?auth\?[^\s<>"'\x00-\x1f]+/);
              if (!match) return false;
              const url = new URL(match[0]);
              if (url.protocol !== 'https:' || url.hostname !== 'accounts.google.com' || url.hash) return false;
              for (const key of url.searchParams.keys()) {
                if (['access_token','refresh_token','id_token','code','client_secret','key'].includes(key.toLowerCase())) return false;
              }
              if (!fs.existsSync(path)) {
                fs.writeFileSync(path + '.tmp', match[0], {mode:0o600, flag:'wx'});
                fs.renameSync(path + '.tmp', path);
              }
              return true;
            }
            let consentRl, consentAnswered = false;
            for (const stream of [process.stdout, process.stderr]) {
              const write = stream.write.bind(stream);
              stream.write = (chunk, ...args) => {
                const text = chunk.toString();
                relay(text);
                if (stream === process.stdout && !consentAnswered && consentRl &&
                    text.includes('Opening authentication page in your browser') && text.includes('[Y/n]')) {
                  consentAnswered = true;
                  const rl = consentRl;
                  // Gemini 0.74.1 registers its line listener immediately after writing the prompt.
                  setImmediate(() => rl.emit('line', 'Y'));
                }
                return write(chunk, ...args);
              };
            }
            const cp = require('node:child_process');
            for (const method of ['spawn', 'execFile']) {
              const original = cp[method];
              cp[method] = function(cmd, args, ...rest) {
                if (!Array.isArray(args) || !args.some(arg => typeof arg === 'string' &&
                    arg.startsWith('https://accounts.google.com/') && relay(arg))) {
                  return original.apply(this, arguments);
                }
                const child = new (require('node:events').EventEmitter)();
                child.unref = () => child;
                process.nextTick(() => {
                  child.emit('spawn');
                  child.exitCode = 0;
                  child.emit('exit', 0, null);
                  child.emit('close', 0, null);
                  const callback = rest.at(-1);
                  if (method === 'execFile' && typeof callback === 'function') callback(null, '', '');
                });
                return child;
              };
            }
            // Add Account already requested opening the browser, not any other CLI action.
            // Both module names normally resolve to the same object. Wrap it only once.
            for (const readline of new Set([require('node:readline'), require('readline')])) {
              const createInterface = readline.createInterface;
              readline.createInterface = function(...args) {
                const rl = createInterface.apply(this, args);
                if (args[0]?.input === process.stdin) consentRl = rl;
                return rl;
              };
            }
            require('node:module').syncBuiltinESMExports();
        """.trimIndent()
    }
}
