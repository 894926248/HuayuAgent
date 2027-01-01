package com.huayu.agent.bridge.contracts

/**
 * Opaque reference key pointing to a secret stored in Android Keystore (AES-GCM).
 *
 * Security invariant: NEVER store plaintext API keys, tokens, or credentials inside
 * [CredentialRef], `redb`, JSONL logs, exceptions, or `ProblemDetails`.
 */
@JvmInline
value class CredentialRef(val key: String) {
    init {
        require(key.isNotBlank()) { "CredentialRef key must not be blank" }
        require(key.length <= MAX_LENGTH) { "CredentialRef key length must be <= $MAX_LENGTH" }
        require(key.none { it.isWhitespace() || it == '\u0000' }) {
            "CredentialRef key must not contain whitespace or NUL characters"
        }
    }

    override fun toString(): String = "CredentialRef($key)"

    companion object {
        const val MAX_LENGTH: Int = 128
    }
}

/**
 * Host secret vault contract implemented via Android Keystore AES-GCM in Wave 3.
 * Callers must zero out returned [CharArray] buffers immediately after transient TLS injection.
 */
interface SecretStore {
    suspend fun resolve(ref: CredentialRef): CharArray?
    suspend fun put(ref: CredentialRef, secret: CharArray)
    suspend fun delete(ref: CredentialRef)
    suspend fun contains(ref: CredentialRef): Boolean
}
