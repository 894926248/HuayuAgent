package com.huayu.agent.platform.exec

import com.huayu.agent.platform.exec.HyGeminiOAuthManager.State
import java.io.File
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

    @Test fun liveBrowserFlowCommitsOnlyAfterMarkerAndNeverCopiesSecrets() = runBlocking {
        store.addApiKey("gemini", "first", "private-key")
        val manager = manager { request ->
            val home = File(request.cwd)
            assertEquals(setOf("HOME=$home", "NO_COLOR=1", "GEMINI_CLI_NO_RELAUNCH=1"), request.env.toSet())
            assertEquals("--require", request.argv[1])
            assertEquals(File(home, "hy-node-compat.cjs"), File(request.argv[2]))
            File(home, ".hy-google-url").writeText(url)
            awaitCancellation()
        }
        val login = launch { manager.signIn("test") }
        val waiting = withTimeout(5000) { manager.state.first { it is State.WaitingBrowserAuth } } as State.WaitingBrowserAuth
        assertEquals(url, waiting.authUrl)
        assertEquals(File(temp.root, "gemini/${waiting.accountId}"), waiting.isolatedHome)
        assertTrue(store.listAccounts("gemini").isEmpty())
        File(waiting.isolatedHome, ".gemini/oauth_creds.json").writeText("opaque-marker")
        withTimeout(5000) { login.join() }
        assertEquals(store.listAccounts("gemini").single(), (manager.state.value as State.SignedIn).account)
        assertFalse(File(waiting.isolatedHome, ".hy-google-url").exists())
        val json = File(temp.root, "accounts.json").readText()
        assertFalse(listOf("private-key", "opaque-marker", url).any { it in json })
    }

    @Test fun oneShotExitWithoutCredentialsFailsAndDoesNotExposeOutput() = runBlocking {
        val manager = manager { HyNodeResult(0, "", "$url\nsecret-test", false) }
        manager.signIn("login")
        assertEquals(State.Failed("OAUTH_INTERACTIVE_TTY_REQUIRED"), manager.state.value)
        assertTrue(store.listAccounts("gemini").isEmpty())
        assertTrue(File(temp.root, "gemini").listFiles()!!.isEmpty())
        manager.reset()
        assertEquals(State.Idle, manager.state.value)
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
