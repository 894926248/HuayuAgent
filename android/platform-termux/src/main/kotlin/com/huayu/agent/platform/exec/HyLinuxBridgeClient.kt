package com.huayu.agent.platform.exec

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID

/** Blocking transport. Call on Dispatchers.IO. Credentials are scoped to the exact origin. */
class HyLinuxBridgeClient(private val config: File, private val vault: HyCliSecretVault) {
    data class Health(val ok: Boolean, val installed: Set<String>)
    data class Result(val ok: Boolean, val exitCode: Int, val version: String?, val stdout: String, val stderr: String)

    companion object {
        const val DEFAULT_ENDPOINT = "http://127.0.0.1:47821"
        private const val MAX_RESPONSE = 512 * 1024
        private val ids = setOf("agy", "claude", "opencode")

        fun validateEndpoint(input: String): String {
            val uri = try { URI(input) } catch (_: java.net.URISyntaxException) { throw IllegalArgumentException("Invalid endpoint") }
            require(uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                uri.rawPath in setOf("", "/") && !uri.rawAuthority.endsWith(':') &&
                (uri.port in 1..65535 || uri.port == -1) &&
                (uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1") && uri.port > 0))) {
                "Use HTTPS or an explicit loopback HTTP port"
            }
            return input.removeSuffix("/")
        }

        private fun key(origin: String) = UUID.nameUUIDFromBytes("huayu-linux:$origin".toByteArray()).toString()
        private fun quote(value: String) = "\"${HyCliInstaller.escapeJson(value)}\""
    }

    fun endpoint(): String? {
        val text = try { Files.readAllBytes(config.toPath()).decodeToString() }
            catch (_: java.nio.file.NoSuchFileException) { return null }
        val origin = try {
            val raw = HyCliJsonParser(text).parseObject()["endpoint"] as? String ?: throw IOException("Invalid bridge configuration")
            validateEndpoint(raw)
        } catch (_: IllegalArgumentException) { throw IOException("Invalid bridge configuration") }
        return origin
    }

    @Synchronized
    fun setupToken(endpoint: String): String {
        val id = key(validateEndpoint(endpoint))
        vault.get(id)?.let { return it }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }.also { vault.put(id, it) }
    }

    @Synchronized
    fun configure(endpoint: String, token: String = setupToken(endpoint)) {
        val origin = validateEndpoint(endpoint)
        require(token.matches(Regex("[!-~]{32,512}"))) { "Invalid bridge token" }
        vault.put(key(origin), token)
        val dir = config.absoluteFile.parentFile!!
        Files.createDirectories(dir.toPath())
        val tmp = Files.createTempFile(dir.toPath(), "bridge", ".tmp")
        try {
            Files.write(tmp, "{\"endpoint\":${quote(origin)}}".toByteArray())
            Files.move(tmp, config.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    /** Do not overwrite a working pairing with a failed connection test. */
    fun testAndConfigure(endpoint: String, token: String): Health {
        val origin = validateEndpoint(endpoint)
        require(token.matches(Regex("[!-~]{32,512}"))) { "Invalid bridge token" }
        val health = parseHealth(exchange(origin, token, "health", null, 20000))
        if (health.ok) configure(origin, token)
        return health
    }

    fun health(): Health = parseHealth(request("health", null, 20000))

    private fun parseHealth(data: Map<String, Any>): Health {
        val clis = data["clis"] as? Map<*, *> ?: throw IOException("Invalid bridge health")
        return Health(data["ok"] == true, ids.filterTo(mutableSetOf()) {
            (clis[it] as? Map<*, *>)?.get("installed") == true
        })
    }

    fun install(cliId: String) = command("install", cliId, 350000)
    fun checkVersion(cliId: String) = command("version", cliId, 10000)
    fun uninstall(cliId: String) = command("uninstall", cliId, 10000)

    fun runPrompt(cliId: String, prompt: String, accountId: String? = null, model: String? = null, timeoutMs: Long = 120000): Result {
        require(timeoutMs in 1..300000 && prompt.isNotBlank() && prompt.toByteArray().size <= 120000)
        return command("run", cliId, timeoutMs.toInt() + 10000, buildString {
            append(",\"prompt\":${quote(prompt)},\"timeoutMs\":$timeoutMs")
            if (accountId != null) append(",\"accountId\":${quote(accountId)}")
            if (model != null) append(",\"model\":${quote(model)}")
        })
    }

    private fun command(operation: String, id: String, timeout: Int, fields: String = ""): Result {
        require(id in ids) { "Unsupported Linux CLI" }
        val data = request("cli/$operation", "{\"cliId\":${quote(id)}$fields}", timeout)
        val code = data["exitCode"] as? Long ?: throw IOException("Invalid bridge exit code")
        val ok = data["ok"] as? Boolean ?: throw IOException("Invalid bridge result")
        val version = (data["version"] as? String)?.let { HyCliInstaller.parseVersion(it) }
        if (code !in 0..255 || ok != (code == 0L) || (ok && operation in setOf("version", "install") && version.isNullOrBlank())) {
            throw IOException("Inconsistent bridge result")
        }
        fun output(name: String): String = when {
            operation == "uninstall" || operation == "version" -> ""
            else -> data[name] as? String ?: throw IOException("Missing bridge output")
        }
        return Result(ok, code.toInt(), version, output("stdout"), output("stderr"))
    }

    private fun request(path: String, body: String?, timeout: Int): Map<String, Any> {
        val origin = endpoint() ?: throw IOException("Linux bridge not configured")
        val token = vault.get(key(origin)) ?: throw IOException("Missing Linux bridge credential")
        return exchange(origin, token, path, body, timeout)
    }

    private fun exchange(origin: String, token: String, path: String, body: String?, timeout: Int): Map<String, Any> {
        val host = if (origin.startsWith("http://localhost:")) origin.replaceFirst("localhost", "127.0.0.1") else origin
        val url = URI("$host/v1/$path").toURL()
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 5000
            connection.readTimeout = timeout
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                val bytes = body.toByteArray()
                connection.doOutput = true
                connection.requestMethod = "POST"
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (status != 200) throw IOException("Linux bridge HTTP $status")
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (bytes.size() + n > MAX_RESPONSE) throw IOException("Linux bridge response too large")
                    bytes.write(buffer, 0, n)
                }
            }
            val parsed = HyCliJsonParser(bytes.toString("UTF-8")).parseObject()
            return parsed.mapValues { (_, value) -> if (value is String) value.replace(token, "[redacted]") else value }
        } catch (_: IllegalArgumentException) {
            throw IOException("Invalid Linux bridge response")
        } catch (e: IOException) {
            throw IOException(e.message?.replace(token, "[redacted]"))
        } finally { connection.disconnect() }
    }
}
