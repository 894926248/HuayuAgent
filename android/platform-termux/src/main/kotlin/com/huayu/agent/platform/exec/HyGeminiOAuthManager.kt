package com.huayu.agent.platform.exec

import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
                val shim = File(home, "hy-node-compat.cjs")
                shim.writeText(COMPAT)
                val config = Files.createDirectory(File(home, ".gemini").toPath())
                Files.write(config.resolve("settings.json"), """{"security":{"auth":{"selectedType":"oauth-personal"}}}""".toByteArray())
                val relay = File(home, ".hy-google-url")
                val result = runCli(home, shim, entry, relay)
                Files.deleteIfExists(relay.toPath())
                status.value = State.Verifying
                synchronized(this@HyGeminiOAuthManager) {
                    job.ensureActive()
                    status.value = if (store.hasGeminiCredentials(home)) {
                        val account = store.finishGeminiLogin(home, label)
                        committed = true
                        State.SignedIn(account)
                    } else if (result?.exitCode == 127) State.Failed("OAUTH_RUNTIME_UNAVAILABLE")
                    else State.Failed(OAUTH_INTERACTIVE_TTY_REQUIRED)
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
    private suspend fun runCli(home: File, shim: File, entry: File, relay: File): HyNodeResult? = coroutineScope {
        val process = async {
            node.run(listOf("--require", shim.path, entry.path), home.path,
                mapOf("HOME" to home.path, "NO_COLOR" to "1", "GEMINI_CLI_NO_RELAUNCH" to "1"), 180_000)
        }
        // HyNodeRunner returns stdio only on exit. Relay the URL while its loopback listener is alive.
        fun publish(url: String) {
            status.value = State.WaitingBrowserAuth(url, home.name, home)
        }
        while (!process.isCompleted) {
            if (relay.isFile && status.value == State.Preparing) {
                extractAuthorizationUrl(relay.readText())?.let(::publish)
            }
            if (store.hasGeminiCredentials(home)) {
                // Give the CLI time to finish writing its own credential and account files before stopping its UI.
                delay(1_000)
                if (!process.isCompleted) {
                    process.cancelAndJoin()
                    return@coroutineScope null
                }
            }
            delay(200)
        }
        val result = process.await()
        if (status.value == State.Preparing) {
            (extractAuthorizationUrl(result.stdout) ?: extractAuthorizationUrl(result.stderr))?.let(::publish)
        }
        result
    }

    companion object {
        const val OAUTH_INTERACTIVE_TTY_REQUIRED = "OAUTH_INTERACTIVE_TTY_REQUIRED"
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
        private val COMPAT = """
            if (process.platform === 'android') Object.defineProperty(process, 'platform', {value:'linux', configurable:true});
            delete process.env.GEMINI_API_KEY;
            delete process.env.GOOGLE_API_KEY;
            const fs = require('node:fs');
            const path = require('node:path').join(process.env.HOME, '.hy-google-url');
            function relay(text) {
              const url = text.match(/https:\/\/accounts\.google\.com\/o\/oauth2\/(?:v2\/)?auth\?[^\s<>"'\x00-\x1f]+/);
              if (!url || fs.existsSync(path)) return;
              const query = new URL(url[0]).searchParams;
              if (['access_token','refresh_token','id_token','code','client_secret','key'].some(k => query.has(k))) return;
              fs.writeFileSync(path + '.tmp', url[0], {mode:0o600, flag:'wx'});
              fs.renameSync(path + '.tmp', path);
            }
            for (const stream of [process.stdout, process.stderr]) {
              const write = stream.write.bind(stream);
              stream.write = (chunk, ...args) => { relay(chunk.toString()); return write(chunk, ...args); };
            }
            const cp = require('node:child_process');
            const spawn = cp.spawn;
            cp.spawn = function(cmd, args, ...rest) {
              if (Array.isArray(args)) for (const arg of args) relay(String(arg));
              return spawn.call(this, cmd, args, ...rest);
            };
            require('node:module').syncBuiltinESMExports();
        """.trimIndent()
    }
}
