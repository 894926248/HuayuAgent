package com.huayu.agent.platform.exec

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

interface HyCliSecretVault {
    fun put(key: String, value: String)
    fun get(key: String): String?
    fun remove(key: String)
}

private fun File.replaceAtomically(bytes: ByteArray) {
    val tmp = Files.createTempFile(parentFile!!.toPath(), "cli-", ".tmp")
    try {
        Files.write(tmp, bytes)
        Files.move(tmp, toPath(), ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(tmp)
    }
}

class AndroidKeystoreCliSecretVault(context: Context) : HyCliSecretVault {
    private val dir = File(context.noBackupFilesDir, "cli-secrets")
    private val alias = "com.huayu.agent.cli.v1"
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private fun file(key: String) = File(dir, UUID.fromString(key).toString())
    private fun existingKey() = store.getKey(alias, null) as SecretKey?

    @Synchronized
    override fun put(key: String, value: String) {
        val target = file(key)
        Files.createDirectories(dir.toPath())
        val secret = existingKey() ?: run {
            check(dir.list()!!.isEmpty()) { "CLI encryption key unavailable" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(key.toByteArray())
        check(cipher.iv.size == 12)
        target.replaceAtomically(cipher.iv + cipher.doFinal(value.toByteArray()))
    }

    override fun get(key: String): String? {
        val bytes = try { Files.readAllBytes(file(key).toPath()) } catch (_: NoSuchFileException) { return null }
        require(bytes.size >= 28) { "Invalid CLI ciphertext" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(existingKey()), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(key.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    override fun remove(key: String) { Files.deleteIfExists(file(key).toPath()) }
}

enum class CliAuthKind { ApiKey, OAuthHome }

data class AccountRecord(
    val id: String,
    val cliId: String,
    val label: String,
    val authKind: CliAuthKind,
    val isolatedHomeDir: File,
    val createdAtEpochMs: Long,
    val active: Boolean,
    val autoRotateOnQuota: Boolean,
    val cooldownUntilEpochMs: Long?,
) {
    fun cooling(nowMs: Long) = cooldownUntilEpochMs != null && cooldownUntilEpochMs > nowMs
}

/** Single app-process writer. Registry and homes are private and excluded from backup. */
class HyCliAccountStore(private val accountHomesRoot: File, private val vault: HyCliSecretVault) {
    private val registry = File(accountHomesRoot, "accounts.json")
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val inUse = mutableSetOf<String>()

    @Synchronized
    fun list(cliId: String) = read().filter { it.cliId == cliId }

    fun listAccounts(cliId: String) = list(cliId).filter { it.authKind == CliAuthKind.OAuthHome }
    fun listApiKeys(cliId: String) = list(cliId).filter { it.authKind == CliAuthKind.ApiKey }

    fun addOAuthAccount(cliId: String, label: String, accountId: String? = null) =
        add(cliId, label, null, false, accountId ?: UUID.randomUUID().toString())

    fun hasOAuthCredentials(account: AccountRecord): Boolean {
        if (account.authKind != CliAuthKind.OAuthHome || account.cliId != "gemini") return false
        val home = File(accountHomesRoot.canonicalFile, "gemini/${account.id}")
        require(UUID.fromString(account.id).toString() == account.id && account.isolatedHomeDir.canonicalFile == home)
        return hasGeminiCredentials(home)
    }

    internal fun hasGeminiCredentials(home: File): Boolean {
        val dir = File(home, ".gemini")
        return dir.canonicalFile == File(home.canonicalFile, ".gemini") &&
            listOf("oauth_creds.json", "google_accounts.json").any {
                Files.isRegularFile(File(dir, it).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }
    }

    fun addApiKey(cliId: String, label: String, apiKey: String, autoRotateOnQuota: Boolean = false): AccountRecord {
        require(apiKey.isNotBlank() && apiKey.none { it.isWhitespace() || it.isISOControl() } && apiKey !in label)
        return add(cliId, label, apiKey, autoRotateOnQuota)
    }

    fun addOAuthHome(cliId: String, label: String, autoRotateOnQuota: Boolean = false) =
        add(cliId, label, null, autoRotateOnQuota)

    @Synchronized
    private fun add(cliId: String, label: String, apiKey: String?, rotate: Boolean,
                    id: String = UUID.randomUUID().toString(), preparedHome: File? = null): AccountRecord {
        val entry = requireNotNull(HyCliCatalog.findById(cliId))
        require(entry.id == cliId && entry.runtimeKind == HyCliRuntimeKind.EmbeddedNode)
        require(label.isNotBlank() && label.length <= 80 && label.none { it.isISOControl() })
        val records = read()
        require(UUID.fromString(id).toString() == id && records.none { it.id == id })
        val home = preparedHome ?: createHome(cliId, id)
        val record = AccountRecord(id, cliId, label.trim(), if (apiKey == null) CliAuthKind.OAuthHome else CliAuthKind.ApiKey,
            home, System.currentTimeMillis(), records.none { it.cliId == cliId }, rotate, null)
        try {
            if (apiKey != null) vault.put(id, apiKey)
            save(records + record)
        } catch (failure: Exception) {
            if (preparedHome == null) Files.delete(home.toPath())
            if (apiKey != null) vault.remove(id)
            throw failure
        }
        return record
    }

    // Do not publish a pending login as an active credential, even if the process dies.
    internal fun prepareGeminiHome() = createHome("gemini", UUID.randomUUID().toString())

    internal fun finishGeminiLogin(home: File, label: String): AccountRecord {
        check(home.canonicalFile == File(accountHomesRoot.canonicalFile, "gemini/${home.name}"))
        check(hasGeminiCredentials(home))
        return add("gemini", label, null, false, home.name, home)
    }

    private fun createHome(cliId: String, id: String): File {
        val home = File(accountHomesRoot, "$cliId/$id").absoluteFile
        Files.createDirectories(home.parentFile!!.toPath())
        check(home.parentFile!!.canonicalFile == File(accountHomesRoot.canonicalFile, cliId))
        val path = home.toPath()
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else {
            // Windows JVM tests inherit the temporary directory ACL.
            Files.createDirectory(path)
        }
        return home
    }

    @Synchronized
    fun setActive(id: String) {
        val records = read()
        val cli = records.single { it.id == id }.cliId
        save(records.map { if (it.cliId == cli) it.copy(active = it.id == id) else it })
    }

    @Synchronized
    fun setAutoRotate(id: String, enabled: Boolean) {
        val records = read()
        val target = records.single { it.id == id }
        save(records.map { if (it == target) it.copy(autoRotateOnQuota = enabled) else it })
    }

    @Synchronized
    fun remove(id: String) {
        check(id !in inUse) { "Account in use" }
        val records = read()
        val target = records.single { it.id == id }
        val remaining = records - target
        val next = remaining.firstOrNull { it.cliId == target.cliId }
        save(remaining.map { if (target.active && it == next) it.copy(active = true) else it })
        if (target.authKind == CliAuthKind.ApiKey) vault.remove(id)
        deleteHome(target.isolatedHomeDir)
    }

    internal fun deleteHome(home: File) {
        // Do not follow symlinks placed by a CLI inside HOME.
        Files.walk(home.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    @Synchronized
    fun markRateLimitedAndRotate(cliId: String, failedAccountId: String, cooldownMs: Long, nowMs: Long): AccountRecord? =
        rateLimited(cliId, failedAccountId, cooldownMs, nowMs, true)

    @Synchronized
    internal fun rateLimited(cliId: String, id: String, cooldownMs: Long, nowMs: Long, rotate: Boolean): AccountRecord? {
        require(cooldownMs > 0)
        val all = read()
        val accounts = all.filter { it.cliId == cliId }
        val failed = accounts.single { it.id == id }
        val index = accounts.indexOf(failed)
        val next = if (rotate && failed.active && failed.autoRotateOnQuota) {
            (accounts.drop(index + 1) + accounts.take(index)).firstOrNull { it.authKind == failed.authKind && it.autoRotateOnQuota && !it.cooling(nowMs) }
        } else null
        val updated = all.map {
            when (it) {
                failed -> it.copy(active = it.active && next == null, cooldownUntilEpochMs = Math.addExact(nowMs, cooldownMs))
                next -> it.copy(active = true)
                else -> it
            }
        }
        save(updated)
        return next?.copy(active = true)
    }

    @Synchronized
    internal fun acquire(account: AccountRecord): String? {
        check(read().single { it.id == account.id }.active)
        val key = if (account.authKind == CliAuthKind.ApiKey) {
            checkNotNull(vault.get(account.id)) { "Missing CLI credential" }.also { check(it.isNotBlank()) }
        } else null
        check(inUse.add(account.id)) { "Account in use" }
        return key
    }

    @Synchronized
    internal fun release(id: String) { check(inUse.remove(id)) }

    // Fixed canonical JSON schema: one object per line. Escape delimiters as Unicode escapes.
    private fun escape(text: String) = text.replace("\\", "\\u005c").replace("\"", "\\u0022")
    private fun unescape(text: String) = text.replace("\\u0022", "\"").replace("\\u005c", "\\")
    private val schema = Regex("""\{"id":"([a-f0-9-]+)","cliId":"([a-z0-9_-]+)","label":"([^"]+)","authKind":"(ApiKey|OAuthHome)","isolatedHomeDir":"([^"]+)","createdAtEpochMs":(\d+),"active":(true|false),"autoRotateOnQuota":(true|false),"cooldownUntilEpochMs":(null|\d+)\}""")

    private fun save(records: List<AccountRecord>) {
        val json = records.joinToString(",\n", "[\n", "\n]") { a ->
            """{"id":"${a.id}","cliId":"${a.cliId}","label":"${escape(a.label)}","authKind":"${a.authKind}","isolatedHomeDir":"${escape(a.isolatedHomeDir.path)}","createdAtEpochMs":${a.createdAtEpochMs},"active":${a.active},"autoRotateOnQuota":${a.autoRotateOnQuota},"cooldownUntilEpochMs":${a.cooldownUntilEpochMs}}"""
        }
        registry.replaceAtomically(json.toByteArray())
        revision.value++
    }

    private fun read(): List<AccountRecord> {
        val json = try { Files.readAllBytes(registry.toPath()).decodeToString(throwOnInvalidSequence = true) }
        catch (_: NoSuchFileException) { return emptyList() }
        require(json.startsWith("[\n") && json.endsWith("\n]"))
        if (json == "[\n\n]") return emptyList()
        val records = json.substring(2, json.length - 2).split(",\n").map { line ->
            val fields = requireNotNull(schema.matchEntire(line)) { "Invalid CLI account metadata" }.groupValues
            val id = fields[1]
            val cli = fields[2]
            require(UUID.fromString(id).toString() == id && HyCliCatalog.findById(cli)?.runtimeKind == HyCliRuntimeKind.EmbeddedNode)
            val home = File(accountHomesRoot, "$cli/$id").absoluteFile
            require(unescape(fields[5]) == home.path && home.isDirectory && home.canonicalFile == File(accountHomesRoot.canonicalFile, "$cli/$id"))
            AccountRecord(id, cli, unescape(fields[3]), CliAuthKind.valueOf(fields[4]), home, fields[6].toLong(),
                fields[7].toBooleanStrict(), fields[8].toBooleanStrict(), fields[9].takeUnless { it == "null" }?.toLong())
        }
        require(records.distinctBy { it.id }.size == records.size)
        require(records.groupBy { it.cliId }.values.all { group -> group.count { it.active } == 1 })
        return records
    }
}
