package com.huayu.agent.platform.exec

import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class BridgeFixture(dir: File) : AutoCloseable {
    val config = File(dir, "bridge.json")
    val client = HyLinuxBridgeClient(config, object : HyCliSecretVault {
        private val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    })
    private val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    val url = "http://127.0.0.1:${server.localPort}"
    val token = client.setupToken(url)
    @Volatile var lastBody = ""
    @Volatile var status = 200
    @Volatile var custom: String? = null
    private val worker = thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (e: SocketException) {
                if (server.isClosed) break else throw e
            }
            socket.use { serve(it) }
        }
    }
    private fun serve(socket: java.net.Socket) {
            val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val path = reader.readLine().split(' ')[1]
            val headers = generateSequence { reader.readLine() }.takeWhile(String::isNotEmpty)
                .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
            val body = CharArray(headers["content-length"]?.toInt() ?: 0)
            for (index in body.indices) body[index] = reader.read().toChar()
            lastBody = String(body.concatToString().toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            val code = if (headers["authorization"] == "Bearer $token") status else 401
            val text = when {
                code != 200 -> "secret: $token"
                else -> custom ?: when (path) {
                    "/v1/health" -> """{"ok":true,"os":"Linux","arch":"aarch64","clis":{"agy":{"installed":true,"version":"2.1"},"claude":{"installed":false,"version":null}}}"""
                    "/v1/cli/install" -> """{"ok":true,"exitCode":0,"version":"agy 2.1","stdout":"installed","stderr":""}"""
                    "/v1/cli/version" -> """{"ok":true,"exitCode":0,"version":"agy 2.1"}"""
                    "/v1/cli/uninstall" -> """{"ok":true,"exitCode":0}"""
                    "/v1/cli/run" -> """{"ok":true,"exitCode":0,"stdout":"reply\n$token","stderr":"$token"}"""
                    else -> error("Unexpected path")
                }
            }
            val bytes = text.toByteArray()
            socket.getOutputStream().apply {
                write("HTTP/1.1 $code Test\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes)
            }
    }
    init { client.configure(url) }
    override fun close() {
        server.close()
        worker.join(2000)
    }
}

class HyLinuxBridgeClientTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun strictOriginsOnly() {
        for (url in listOf("http://127.0.0.1:47821", "http://localhost:1", "https://example.org", "https://example.org:8443")) {
            assertEquals(url, HyLinuxBridgeClient.validateEndpoint(url))
        }
        for (url in listOf("http://example.org:88", "http://localhost", "http://127.0.0.1:0", "http://localhost:65536",
            "http://localhost.evil:1", "https://a@host", "https://host/path", "https://host?q=key", "https://host#x", "file:///tmp")) {
            assertThrows(IllegalArgumentException::class.java) { HyLinuxBridgeClient.validateEndpoint(url) }
        }
    }

    @Test fun authenticationAndScopedVault() = BridgeFixture(temp.root).use { f ->
        assertTrue(f.token.matches(Regex("[0-9a-f]{64}")))
        assertEquals(f.token, f.client.setupToken(f.url))
        assertNotEquals(f.token, f.client.setupToken("https://other.host"))
        assertFalse(f.config.readText().contains(f.token))
        assertEquals(setOf("agy"), f.client.health().installed)
        val error = assertThrows(IOException::class.java) { f.client.testAndConfigure(f.url, "x".repeat(32)) }
        assertTrue(f.client.health().ok)
        assertTrue(error.message!!.contains("401"))
        assertFalse(error.toString().contains(f.token))
    }

    @Test fun allowlistedRoundTripAndRedaction() = BridgeFixture(temp.root).use { f ->
        assertEquals("agy 2.1", f.client.install("agy").version)
        assertEquals("agy 2.1", f.client.checkVersion("agy").version)
        val result = f.client.runPrompt("agy", "a\n\"你好", "account", "model", 321)
        assertEquals("reply\n[redacted]", result.stdout)
        assertEquals("[redacted]", result.stderr)
        assertEquals(mapOf("prompt" to "a\n\"你好", "model" to "model", "accountId" to "account", "timeoutMs" to 321L,
            "cliId" to "agy"), HyCliJsonParser(f.lastBody).parseObject())
        assertTrue(f.client.uninstall("agy").ok)
        assertThrows(IllegalArgumentException::class.java) { f.client.install("bash") }
        Unit
    }

    @Test fun malformedOversizedAndRedirectResponsesFailClosed() = BridgeFixture(temp.root).use { f ->
        for (body in listOf("x".repeat(524289), "{\"ok\":${f.token}}", "{\"ok\":true,\"ok\":false}")) {
            f.custom = body
            val error = assertThrows(IOException::class.java) { f.client.health() }
            assertFalse(error.toString().contains(f.token))
        }
        f.status = 302
        assertThrows(IOException::class.java) { f.client.install("claude") }
        Unit
    }
}
