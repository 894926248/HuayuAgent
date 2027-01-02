package com.huayu.agent.platform.exec

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HyCliSessionRunnerTest {
    @get:Rule val temp = TemporaryFolder()
    private val accounts by lazy { HyCliAccountStore(temp.root, MemoryCliVault()) }
    private fun runner(run: (HyNodeRequest) -> HyNodeResult) = HyCliSessionRunner(
        accounts, HyNodeRunner { run(it) }, { File(temp.root, "installed.js") }, { 1_000L },
    )

    @Test fun isolatedEnvironmentAndRedactedOutput() = runBlocking {
        val a = accounts.addApiKey("gemini", "work", "test-key")
        val runner = runner { req ->
            assertEquals(a.isolatedHomeDir.path, req.cwd)
            assertEquals(setOf("HOME=${req.cwd}", "GEMINI_API_KEY=test-key", "GEMINI_CLI_NO_RELAUNCH=1", "NO_COLOR=1"), req.env.toSet())
            assertEquals("--require", req.argv[1])
            val shim = File(req.argv[2])
            assertEquals("hy-node-compat.cjs", shim.name)
            assertFalse(shim.readText().contains("test-key"))
            assertTrue(req.argv.none { "test-key" in it })
            assertEquals("--prompt=hello", req.argv.last())
            HyNodeResult(1, "test-key", "error: test-key", false)
        }
        val result = runner.runPrompt("gemini", "hello", 5000)
        assertFalse(result.toString().contains("test-key"))
        assertEquals(a.id, result.accountId)
        assertNull(result.rotatedFromAccountId)
    }

    @Test fun trustsOnlyGeminiHomeAndPreservesExistingDecision() = runBlocking {
        val home = accounts.addOAuthHome("gemini", "work").isolatedHomeDir
        val trust = File(home, ".gemini/trustedFolders.json")
        val path = home.canonicalPath.replace("\\", "\\\\")
        val session = runner {
            assertTrue(trust.isFile)
            HyNodeResult(55, "", "Folder not trusted\nAuthorization: Bearer secret", false)
        }
        val failure = session.runPrompt("gemini", "hello", 5000)
        assertEquals("Folder not trusted\n[REDACTED]", failure.stderr)
        assertEquals("""{"$path":"TRUST_FOLDER"}""", trust.readText())
        trust.writeText("{}")
        session.runPrompt("gemini", "hello", 5000)
        assertEquals("{}", trust.readText())
    }

    @Test fun geminiModelIsPreservedAcrossQuotaRotation() = runBlocking {
        accounts.addApiKey("gemini", "first", "key-a", true)
        accounts.addApiKey("gemini", "second", "key-b", true)
        var calls = 0
        runner { request ->
            assertFalse(request.keepAliveForeground)
            assertEquals(listOf("-m", "gemini-2.5-pro", "--prompt=hello"), request.argv.drop(4))
            if (++calls == 1) HyNodeResult(1, "", "HTTP 429", false) else HyNodeResult(0, "ok", "", false)
        }.runPrompt("gemini", "hello", 5000, model = "gemini-2.5-pro")
        assertEquals(2, calls)
    }

    @Test fun automaticGeminiModelOmitsFlag() = runBlocking {
        accounts.addOAuthHome("gemini", "work")
        val session = runner { request ->
            assertEquals(listOf("--prompt=hello"), request.argv.drop(4))
            HyNodeResult(0, "ok", "", false)
        }
        for (model in listOf(null, "gemini-cli-auto")) {
            session.runPrompt("gemini", "hello", 5000, model = model)
        }
    }

    @Test fun onlyTwoAttemptsEvenWhenRetryAlsoExhausted() = runBlocking {
        val a = accounts.addApiKey("gemini", "a", "key-a", true)
        val b = accounts.addApiKey("gemini", "b", "key-b", true)
        accounts.addApiKey("gemini", "c", "key-c", true)
        val calls = mutableListOf<String>()
        val result = runner { req ->
            calls += req.cwd
            if (calls.size == 1) HyNodeResult(1, "", "HTTP 429", false) else {
                assertTrue("GEMINI_API_KEY=key-b" in req.env)
                HyNodeResult(1, "RESOURCE_EXHAUSTED key-b", "", false)
            }
        }.runPrompt("gemini", "hello", 5000)
        assertEquals(listOf(a.isolatedHomeDir.path, b.isolatedHomeDir.path), calls)
        assertEquals(a.id, result.rotatedFromAccountId)
        assertEquals(b.id, result.accountId)
        assertFalse("key-b" in result.stdout)
        assertEquals(b.id, accounts.list("gemini").single { it.active }.id)
        assertEquals(2, accounts.list("gemini").count { it.cooling(1001) })
    }

    @Test fun successTimeoutAndUnrelatedErrorsNeverRotate() = runBlocking {
        val a = accounts.addOAuthHome("gemini", "a", true)
        accounts.addOAuthHome("gemini", "b", true)
        for (raw in listOf(HyNodeResult(0, "quota exceeded", "", false), HyNodeResult(1, "", "line 429", false),
            HyNodeResult(124, "", "HTTP 429", true), HyNodeResult(1, "", "HTTP 401", false))) {
            var calls = 0
            val result = runner { calls++; raw }.runPrompt("gemini", "hello", 5000)
            assertEquals(1, calls)
            assertEquals(a.id, result.accountId)
        }
    }

    @Test fun quotaInStdoutRetriesSuccessfully() = runBlocking {
        val a = accounts.addOAuthHome("gemini", "a", true)
        val b = accounts.addOAuthHome("gemini", "b", true)
        val result = runner {
            if (it.cwd == a.isolatedHomeDir.path) HyNodeResult(1, "Quota exceeded", "", false)
            else HyNodeResult(0, "ok", "", false)
        }.runPrompt("gemini", "hello", 5000)
        assertEquals(HyCliPromptResult(0, "ok", "", b.id, a.id), result)
    }

    @Test fun runtimeExceptionDoesNotExposeEnvironment() {
        val a = accounts.addApiKey("gemini", "work", "sensitive-key")
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { runner { error(it.env.joinToString()) }.runPrompt("gemini", "hello", 5000) }
        }
        assertFalse(failure.stackTraceToString().contains("sensitive-key"))
        accounts.remove(a.id)
    }
}
