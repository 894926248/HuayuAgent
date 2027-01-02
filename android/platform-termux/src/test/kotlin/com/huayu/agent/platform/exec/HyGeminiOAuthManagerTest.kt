package com.huayu.agent.platform.exec

import com.huayu.agent.platform.exec.HyGeminiOAuthManager.State
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HyGeminiOAuthManagerTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { HyCliAccountStore(temp.root, MemoryCliVault()) }
    private val url = "https://accounts.google.com/o/oauth2/v2/auth?response_type=code&state=test"
    private fun manager(run: suspend (HyNodeRequest) -> HyNodeResult) =
        HyGeminiOAuthManager(store, HyNodeRunner(run)) { File(temp.root, "gemini.js") }

    @Test fun onlyGoogleAuthorizationEndpointsAreAccepted() {
        assertEquals(url, HyGeminiOAuthManager.extractAuthorizationUrl("Login:\n$url\n"))
        for (bad in listOf("http://accounts.google.com", "https://accounts.google.com.evil.test",
            "https://accounts.google.com@evil.test", "https://evil.test@accounts.google.com",
            "https://accounts.google.com:443", "https://evil.test/?url=https://accounts.google.com")) {
            assertNull(HyGeminiOAuthManager.extractAuthorizationUrl(url.replace("https://accounts.google.com", bad)))
        }
        assertNull(HyGeminiOAuthManager.extractAuthorizationUrl("https://accounts.google.com/logout"))
        assertNull(HyGeminiOAuthManager.extractAuthorizationUrl("$url&access_token=test"))
        assertNull(HyGeminiOAuthManager.extractAuthorizationUrl("javascript:$url"))
    }

    @Test fun seedCreatesBothAuthKeysAndPreservesExistingSettings() {
        HyGeminiOAuthManager.seedSettings(temp.root)
        val settings = File(temp.root, ".gemini/settings.json")
        assertEquals("""{"security":{"auth":{"selectedType":"oauth-personal"}},"selectedAuthType":"oauth-personal"}""", settings.readText())
        val custom = """{"security":{"auth":{"selectedType":"other"}},"theme":"light"}"""
        settings.writeText(custom)
        HyGeminiOAuthManager.seedSettings(temp.root)
        assertEquals(custom, settings.readText())
    }

    @Test fun bridgeRestrictsGoogleOriginAndInterceptsBrowserLaunch() {
        val js = HyGeminiOAuthManager.BRIDGE
        assertFalse(js.contains("TERMUX_VERSION"))
        assertTrue(js.contains("url.protocol !== 'https:' || url.hostname !== 'accounts.google.com'"))
        assertTrue(js.contains("arg.startsWith('https://accounts.google.com/')"))
        assertTrue(js.contains("['spawn', 'execFile']"))
        assertTrue(js.contains("fs.renameSync(path + '.tmp', path)"))
    }

    @Test fun gemini0741BrowserPromptGetsExactlyOneLineAfterListenerRegistration() {
        val bridge = temp.newFile("bridge.cjs").apply { writeText(HyGeminiOAuthManager.BRIDGE) }
        val smoke = temp.newFile("smoke.cjs").apply {
            writeText("""
                const assert = require('node:assert/strict');
                const readline = require(process.argv[2]);
                const tick = () => new Promise(resolve => setImmediate(resolve));
                const prompt = '\nOpening authentication page in your browser. Do you want to continue? [Y/n]: ';
                // A drained event loop with an unresolved Promise must fail the smoke test.
                process.exitCode = 1;
                (async () => {
                  const rl = readline.createInterface({input: process.stdin, terminal: false});
                  const other = readline.createInterface({input: new (require('node:stream').PassThrough)()});
                  other.on('line', () => assert.fail('unexpected non-stdin consent'));
                  const answers = [];
                  rl.on('line', line => answers.push(line));
                  process.stdout.write('Delete data? [Y/n]: ');
                  process.stdout.write('Opening authentication page in your browser [y/N]: ');
                  process.stderr.write(prompt);
                  await tick();
                  assert.deepEqual(answers, []);
                  process.stdout.write(prompt);
                  const answer = await new Promise(resolve => rl.on('line', line => resolve(line)));
                  assert.equal(answer, 'Y');
                  process.stdout.write(prompt);
                  await tick();
                  assert.deepEqual(answers, ['Y']);
                  rl.close();
                  other.close();
                  process.exitCode = 0;
                })();
            """.trimIndent())
        }
        for (module in listOf("readline", "node:readline")) {
            val node = ProcessBuilder("node", "--require", bridge.path, smoke.path, module)
                .redirectErrorStream(true).start()
            try {
                node.outputStream.close() // Embedded stdin is already at EOF.
                assertTrue(node.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(node.inputStream.bufferedReader().readText(), 0, node.exitValue())
            } finally {
                node.destroyForcibly()
            }
        }
    }

    @Test fun liveBrowserFlowCommitsOnlyAfterMarkerAndNeverCopiesSecrets() = runBlocking {
        val exit = CompletableDeferred<Unit>()
        store.addApiKey("gemini", "first", "private-key")
        val manager = manager { request ->
            val home = File(request.cwd)
            val relay = File(home, ".hy-google-url")
            assertEquals(setOf("HOME=$home", "NO_COLOR=1", "GEMINI_CLI_NO_RELAUNCH=1", "DISPLAY=:0",
                "HY_OAUTH_URL_FILE=$relay"), request.env.toSet())
            val bridge = File(home, "hy-node-oauth-bridge.cjs")
            assertEquals(HyGeminiOAuthManager.BRIDGE, bridge.readText())
            assertEquals(listOf("node", "--require", bridge.path, File(temp.root, "gemini.js").path, "-p", "ping"), request.argv.toList())
            relay.writeText(url)
            exit.await()
            HyNodeResult(0, "", "", false)
        }
        val login = launch { manager.signIn("test") }
        val waiting = withTimeout(5000) { manager.state.first { it is State.WaitingBrowserAuth } } as State.WaitingBrowserAuth
        assertEquals(url, waiting.authUrl)
        assertEquals(File(temp.root, "gemini/${waiting.accountId}"), waiting.isolatedHome)
        assertTrue(store.listAccounts("gemini").isEmpty())
        File(waiting.isolatedHome, ".gemini/oauth_creds.json").writeText("opaque-marker")
        exit.complete(Unit)
        withTimeout(5000) { login.join() }
        assertTrue((manager.state.value as State.SignedIn).account.active)
        assertFalse(File(waiting.isolatedHome, "hy-node-oauth-bridge.cjs").exists())
        assertEquals(store.listAccounts("gemini").single(), (manager.state.value as State.SignedIn).account)
        assertFalse(File(waiting.isolatedHome, ".hy-google-url").exists())
        val json = File(temp.root, "accounts.json").readText()
        assertFalse(listOf("private-key", "opaque-marker", url).any { it in json })
    }

    @Test fun oneShotExitWithoutCredentialsFailsAndDoesNotExposeOutput() = runBlocking {
        val manager = manager { HyNodeResult(0, "", "$url\nsecret-test", false) }
        manager.signIn("login")
        assertEquals(State.Failed("exit=0"), manager.state.value)
        assertTrue(store.listAccounts("gemini").isEmpty())
        assertTrue(File(temp.root, "gemini").listFiles()!!.isEmpty())
        manager.reset()
        assertEquals(State.Idle, manager.state.value)
    }

    @Test fun emptyMarkerDoesNotCountAndOnlySafeDiagnosticIsPublished() = runBlocking {
        val manager = manager {
            File(it.cwd, ".gemini/oauth_creds.json").createNewFile()
            HyNodeResult(1, "", "EADDRINUSE $url secret-test", false)
        }
        manager.signIn("test")
        assertEquals(State.Failed("exit=1, EADDRINUSE"), manager.state.value)
        assertTrue(store.listAccounts("gemini").isEmpty())
    }

    @Test fun runnerFailureIsRedactedAndDoesNotPublishAnAccount() = runBlocking {
        val manager = manager { error("sensitive runner output") }
        manager.signIn("test")
        assertEquals(State.Failed("OAUTH_LOGIN_FAILED"), manager.state.value)
        assertTrue(store.listAccounts("gemini").isEmpty())
        assertTrue(File(temp.root, "gemini").listFiles()!!.isEmpty())
    }

    @Test fun cancellationRemovesPendingHome() = runBlocking {
        val manager = manager { request ->
            File(request.cwd, ".hy-google-url").writeText(url)
            awaitCancellation()
        }
        val login = launch { manager.signIn("test") }
        withTimeout(5000) { manager.state.first { it is State.WaitingBrowserAuth } }
        manager.cancel()
        withTimeout(5000) { login.join() }
        assertEquals(State.Idle, manager.state.value)
        assertTrue(File(temp.root, "gemini").listFiles()!!.isEmpty())
    }
}
