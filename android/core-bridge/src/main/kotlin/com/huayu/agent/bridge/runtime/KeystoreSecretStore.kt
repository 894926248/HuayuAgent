package com.huayu.agent.bridge.runtime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.FileOutputStream
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.bridge.contracts.SecretStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A non-exportable application key; only nonce || ciphertext || tag lives on disk. */
class KeystoreSecretStore(context: Context) : SecretStore {
    private val directory = File(context.noBackupFilesDir, "huayu-vault")

    private fun path(ref: CredentialRef): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(ref.key.toByteArray())
        return File(directory, digest.joinToString("") { "%02x".format(it) })
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = store.getKey(ALIAS, null)
        if (existing != null) return existing as SecretKey
        check(create) { "Vault key unavailable" }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(lock, block)
    }

    override suspend fun put(ref: CredentialRef, secret: CharArray) = locked {
        // A missing key with existing vault data must never silently rotate the key.
        val fresh = Files.notExists(directory.toPath())
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = fresh))
        cipher.updateAAD(ref.key.toByteArray())
        check(cipher.iv.size == NONCE_SIZE)
        val bytes = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(secret))
        val ciphertext = try {
            cipher.doFinal(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining())
        } finally {
            bytes.array().fill(0)
        }
        Files.createDirectories(directory.toPath())
        val file = path(ref)
        val pending = File(directory, "${file.name}.pending")
        try {
            FileOutputStream(pending).use { stream ->
                stream.write(cipher.iv)
                stream.write(ciphertext)
                stream.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(pending.toPath())
        }
        Unit
    }

    override suspend fun resolve(ref: CredentialRef): CharArray? = locked {
        val record = try {
            Files.readAllBytes(path(ref).toPath())
        } catch (_: NoSuchFileException) {
            return@locked null
        }
        check(record.size >= NONCE_SIZE + 16) { "Invalid vault record" }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, record, 0, NONCE_SIZE))
        cipher.updateAAD(ref.key.toByteArray())
        val bytes = cipher.doFinal(record, NONCE_SIZE, record.size - NONCE_SIZE)
        try {
            val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
            try { CharArray(chars.remaining()).also { chars.get(it) } } finally { chars.array().fill('\u0000') }
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun contains(ref: CredentialRef): Boolean = locked {
        try {
            Files.newInputStream(path(ref).toPath()).use { true }
        } catch (_: NoSuchFileException) {
            false
        }
    }

    override suspend fun delete(ref: CredentialRef) = locked {
        val file = path(ref)
        Files.deleteIfExists(File(directory, "${file.name}.pending").toPath())
        Files.deleteIfExists(file.toPath())
        Unit
    }

    private companion object {
        val lock = Any()
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "com.huayu.agent.vault.v1"
        const val NONCE_SIZE = 12
    }
}
