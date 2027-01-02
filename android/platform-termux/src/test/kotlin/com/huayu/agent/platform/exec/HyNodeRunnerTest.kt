package com.huayu.agent.platform.exec

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HyNodeRunnerTest {
    @get:Rule val folder = TemporaryFolder()
    private val cwd get() = folder.root.absolutePath

    @Test fun `only a disconnected runner uses a valid exit sidecar`() {
        val status = folder.newFile()
        for (text in listOf("", "-1", "256", "bad")) {
            status.writeText(text)
            assertEquals(125, status.resolveNodeExit(125))
        }
        for (code in listOf(0, 1, 255)) {
            status.writeText(code.toString())
            assertEquals(code, status.resolveNodeExit(125))
            assertEquals(17, status.resolveNodeExit(17))
        }
        assertTrue(status.delete())
        assertEquals(125, status.resolveNodeExit(125))
    }

    @Test fun `output reads only the bounded byte prefix`() {
        val file = folder.newFile()
        file.writeText("花雨abc")
        assertEquals("花雨", file.readNodeOutput(6))
        assertEquals("花雨abc", file.readNodeOutput())
        file.writeBytes(ByteArray(80_000) { 65 })
        assertEquals(65_536, file.readNodeOutput().length)
    }

    @Test fun `argv and environment retain empty values spaces and equals`() = runTest {
        val expected = HyNodeResult(17, "stdout", "stderr", false)
        val runner = HyNodeRunner { request ->
            assertArrayEquals(arrayOf("node", "-e", "a b", ""), request.argv)
            assertArrayEquals(arrayOf("X=a=b", "Y="), request.env)
            assertEquals(cwd, request.cwd)
            expected
        }
        assertEquals(expected, runner.run(listOf("-e", "a b", ""), cwd, mapOf("X" to "a=b", "Y" to "")))
    }

    @Test fun `invalid requests never bind`() = runTest {
        val runner = HyNodeRunner { error("unexpected dispatch") }
        suspend fun rejects(block: suspend () -> Unit) {
            assertTrue(runCatching { block() }.exceptionOrNull() is IllegalArgumentException)
        }
        rejects { runner.run(listOf("a\u0000b"), cwd) }
        rejects { runner.run(listOf("x".repeat(131072)), cwd) }
        rejects { runner.run(emptyList(), "relative") }
        rejects { runner.run(emptyList(), cwd + '\u0000') }
        rejects { runner.run(emptyList(), cwd, timeoutMs = 0) }
        for (key in listOf("", "=X", "X\u0000")) {
            rejects { runner.run(emptyList(), cwd, mapOf(key to "value")) }
        }
        rejects { runner.run(emptyList(), cwd, mapOf("X" to "\u0000")) }
    }

    @Test fun `timeout cancels dispatch and releases the process slot`() = runTest {
        var cancelled = false
        val runner = HyNodeRunner {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val result = runner.run(emptyList(), cwd, timeoutMs = 50)
        assertTrue(cancelled)
        assertTrue(result.timedOut)
        assertEquals(124, result.exitCode)
        val unavailable = HyNodeRunner { null }.run(emptyList(), cwd)
        assertFalse(unavailable.timedOut)
        assertEquals(127, unavailable.exitCode)
        assertTrue(unavailable.stderr.contains("unavailable"))
    }
}
