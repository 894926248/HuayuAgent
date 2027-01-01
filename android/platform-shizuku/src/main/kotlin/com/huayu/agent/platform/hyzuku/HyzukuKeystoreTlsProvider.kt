package com.huayu.agent.platform.hyzuku

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.huayu.agent.bridge.contracts.CredentialRef
import java.math.BigInteger
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.Locale
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal

/**
 * Supported asymmetric key algorithms for `Hyzuku` client TLS certificates stored in Android Keystore.
 */
enum class HyzukuKeyAlgorithm(val jcaAlgorithm: String) {
    EC(KeyProperties.KEY_ALGORITHM_EC),
    RSA(KeyProperties.KEY_ALGORITHM_RSA),
}

/**
 * Redacted exception raised when `Hyzuku` cannot construct a TLS [SSLContext] for a [CredentialRef].
 * Never carries private key material, pairing codes, or raw Keystore secrets.
 */
class HyzukuTlsException(
    val reasonCode: String,
    detail: String? = null,
    cause: Throwable? = null,
) : RuntimeException(
    WirelessErrorRedactor.redact(detail) ?: reasonCode,
    cause,
)

/**
 * Testable factory contract producing a configured [SSLContext] for a validated [CredentialRef].
 *
 * Production builds wire [HyzukuKeystoreTlsProvider] backed by `AndroidKeyStore`; JVM unit tests
 * may substitute [SystemDefaultTlsContextFactory] or a custom test double without Keystore hardware.
 */
fun interface TlsContextFactory {
    fun createContext(keyRef: CredentialRef): SSLContext

    fun createSocketFactory(keyRef: CredentialRef): SSLSocketFactory =
        createContext(keyRef).socketFactory
}

/**
 * Adapts any [TlsContextFactory] into a [WirelessSocketTransportFactory] for
 * [DefaultWirelessAdbPairingClient] using strict TLS 1.3/1.2 transport enforcement.
 */
fun TlsContextFactory.asWirelessTransportFactory(
    allowLocalLan: Boolean = true,
): WirelessSocketTransportFactory = WirelessSocketTransportFactory { target, keyRef, timeoutMs ->
    TlsSocketTransport.connect(
        target = target,
        timeoutMs = timeoutMs,
        sslSocketFactory = createContext(keyRef).socketFactory,
        allowLocalLan = allowLocalLan,
    )
}

/**
 * Safe JVM-compatible fallback [TlsContextFactory] for unit tests and non-Keystore hosts.
 * Still enforces [HyzukuKeyAliasPolicy.requireSafeKeyRef] so secret-like refs are always rejected.
 */
class SystemDefaultTlsContextFactory(
    private val contextProvider: () -> SSLContext = { SSLContext.getDefault() },
) : TlsContextFactory {
    override fun createContext(keyRef: CredentialRef): SSLContext {
        HyzukuKeyAliasPolicy.requireSafeKeyRef(keyRef)
        return contextProvider()
    }
}

/**
 * Abstraction over Keystore lifecycle operations enabling deterministic JVM testing of
 * [HyzukuKeystoreTlsProvider] without Android Keystore hardware.
 */
interface HyzukuKeyStoreBackend {
    fun loadKeyStore(): KeyStore
    fun ensureKeyPair(
        keyStore: KeyStore,
        alias: String,
        algorithm: HyzukuKeyAlgorithm,
        rsaKeySizeBits: Int,
        certificateSubject: String,
        validityYears: Int,
    )
}

/**
 * Default backend backed strictly by hardware/OS-isolated `AndroidKeyStore`.
 * Private keys are generated inside the Keystore boundary and never touch plaintext disk storage.
 */
class AndroidKeyStoreBackend(
    private val providerName: String = ANDROID_KEYSTORE_PROVIDER,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val secureRandom: SecureRandom = SecureRandom(),
) : HyzukuKeyStoreBackend {

    override fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(providerName).apply { load(null) }

    override fun ensureKeyPair(
        keyStore: KeyStore,
        alias: String,
        algorithm: HyzukuKeyAlgorithm,
        rsaKeySizeBits: Int,
        certificateSubject: String,
        validityYears: Int,
    ) {
        if (keyStore.containsAlias(alias)) return

        val nowMs = clockMs()
        val notBefore = Date(nowMs - CLOCK_SKEW_LEEWAY_MS)
        val notAfter = Date(nowMs + validityYears.toLong() * MILLIS_PER_YEAR)
        val serial = BigInteger(127, secureRandom).add(BigInteger.ONE)

        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setDigests(
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal(certificateSubject))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(notBefore)
            .setCertificateNotAfter(notAfter)

        when (algorithm) {
            HyzukuKeyAlgorithm.EC -> {
                builder.setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE_NAME))
            }

            HyzukuKeyAlgorithm.RSA -> {
                builder.setKeySize(rsaKeySizeBits)
                builder.setSignaturePaddings(
                    KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                    KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                )
            }
        }

        val generator = KeyPairGenerator.getInstance(algorithm.jcaAlgorithm, providerName)
        generator.initialize(builder.build())
        generator.generateKeyPair()
    }

    companion object {
        const val ANDROID_KEYSTORE_PROVIDER: String = "AndroidKeyStore"
        private const val EC_CURVE_NAME: String = "secp256r1"
        private const val CLOCK_SKEW_LEEWAY_MS: Long = 5L * 60L * 1000L
        private const val MILLIS_PER_YEAR: Long = 365L * 24L * 60L * 60L * 1000L
    }
}

/**
 * Generates or loads a non-exportable EC/RSA client certificate and private key in
 * `AndroidKeyStore` (zero plaintext key material on disk) and produces a configured
 * [SSLContext] for [DefaultWirelessAdbPairingClient].
 *
 * Keystore access is strictly lazy: constructing this provider performs zero I/O or IPC.
 */
class HyzukuKeystoreTlsProvider(
    private val keyAlgorithm: HyzukuKeyAlgorithm = HyzukuKeyAlgorithm.EC,
    private val rsaKeySizeBits: Int = DEFAULT_RSA_KEY_SIZE_BITS,
    private val aliasPrefix: String = DEFAULT_ALIAS_PREFIX,
    private val certificateSubject: String = DEFAULT_CERTIFICATE_SUBJECT,
    private val validityYears: Int = DEFAULT_VALIDITY_YEARS,
    private val trustManagersProvider: () -> Array<TrustManager>? = { null },
    private val keyStoreBackend: HyzukuKeyStoreBackend = AndroidKeyStoreBackend(),
    private val fallbackFactory: TlsContextFactory? = null,
    private val secureRandom: SecureRandom = SecureRandom(),
) : TlsContextFactory {

    private val lock = Any()

    init {
        require(rsaKeySizeBits >= MIN_RSA_KEY_SIZE_BITS) {
            "rsaKeySizeBits must be at least $MIN_RSA_KEY_SIZE_BITS"
        }
        require(aliasPrefix.isNotBlank() && ALIAS_PREFIX_REGEX.matches(aliasPrefix)) {
            "aliasPrefix contains disallowed characters"
        }
        require(certificateSubject.isNotBlank()) {
            "certificateSubject must not be blank"
        }
        require(validityYears > 0) {
            "validityYears must be positive"
        }
    }

    /**
     * Maps a validated opaque [CredentialRef] to a deterministic, secret-free Keystore alias.
     */
    fun resolveAlias(keyRef: CredentialRef): String {
        HyzukuKeyAliasPolicy.requireSafeKeyRef(keyRef)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(keyRef.key.toByteArray(StandardCharsets.UTF_8))
        val suffix = digest.take(ALIAS_HASH_BYTES).joinToString("") { "%02x".format(it) }
        return "$aliasPrefix$suffix"
    }

    /**
     * Returns whether a client identity already exists in the Keystore for [keyRef].
     */
    fun hasIdentity(keyRef: CredentialRef): Boolean {
        val alias = resolveAlias(keyRef)
        return runCatching {
            synchronized(lock) {
                keyStoreBackend.loadKeyStore().containsAlias(alias)
            }
        }.getOrDefault(false)
    }

    /**
     * Removes the Keystore entry associated with [keyRef], returning `true` if deleted.
     */
    fun deleteIdentity(keyRef: CredentialRef): Boolean {
        val alias = resolveAlias(keyRef)
        return runCatching {
            synchronized(lock) {
                val store = keyStoreBackend.loadKeyStore()
                if (!store.containsAlias(alias)) return@synchronized false
                store.deleteEntry(alias)
                true
            }
        }.getOrDefault(false)
    }

    /**
     * Returns the lowercase SHA-256 hex fingerprint of the public X.509 certificate for [keyRef],
     * or `null` if unavailable. Never exposes private key material.
     */
    fun certificateFingerprintSha256(keyRef: CredentialRef): String? {
        val alias = resolveAlias(keyRef)
        return runCatching {
            synchronized(lock) {
                val store = keyStoreBackend.loadKeyStore()
                val cert = store.getCertificate(alias) as? X509Certificate ?: return@synchronized null
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                digest.joinToString("") { "%02x".format(it) }
            }
        }.getOrNull()
    }

    /**
     * Creates a TLS [SSLContext] bound strictly to the client key & certificate for [keyRef].
     * Delegates to [fallbackFactory] when Keystore hardware is unavailable and a fallback is provided.
     */
    override fun createContext(keyRef: CredentialRef): SSLContext {
        val alias = resolveAlias(keyRef)
        return try {
            synchronized(lock) {
                val keyStore = keyStoreBackend.loadKeyStore()
                keyStoreBackend.ensureKeyPair(
                    keyStore = keyStore,
                    alias = alias,
                    algorithm = keyAlgorithm,
                    rsaKeySizeBits = rsaKeySizeBits,
                    certificateSubject = certificateSubject,
                    validityYears = validityYears,
                )
                buildSslContext(keyStore, alias)
            }
        } catch (err: Exception) {
            if (fallbackFactory != null) {
                return fallbackFactory.createContext(keyRef)
            }
            if (err is HyzukuTlsException) throw err
            throw HyzukuTlsException(
                reasonCode = ERR_KEYSTORE_UNAVAILABLE,
                detail = "Keystore TLS initialization failed (${err.javaClass.simpleName})",
                cause = err,
            )
        }
    }

    private fun buildSslContext(keyStore: KeyStore, alias: String): SSLContext {
        val entryAlgorithm = (keyStore.getCertificate(alias) as? X509Certificate)?.publicKey?.algorithm
            ?: keyAlgorithm.jcaAlgorithm
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, null)
        val baseKeyManager = kmf.keyManagers.filterIsInstance<X509KeyManager>().firstOrNull()
            ?: throw HyzukuTlsException(
                reasonCode = ERR_KEY_MANAGER_MISSING,
                detail = "No X509KeyManager available for Keystore",
            )
        val scopedKeyManager: KeyManager = ScopedAliasX509KeyManager(
            delegate = baseKeyManager,
            targetAlias = alias,
            entryAlgorithm = entryAlgorithm,
        )
        val sslContext = selectTlsContext()
        sslContext.init(arrayOf(scopedKeyManager), trustManagersProvider(), secureRandom)
        return sslContext
    }

    private fun selectTlsContext(): SSLContext {
        for (protocol in PREFERRED_TLS_PROTOCOLS) {
            val ctx = runCatching { SSLContext.getInstance(protocol) }.getOrNull()
            if (ctx != null) return ctx
        }
        throw HyzukuTlsException(
            reasonCode = ERR_TLS_PROTOCOL_UNAVAILABLE,
            detail = "No supported TLS SSLContext protocol available",
        )
    }

    private class ScopedAliasX509KeyManager(
        private val delegate: X509KeyManager,
        private val targetAlias: String,
        private val entryAlgorithm: String,
    ) : X509ExtendedKeyManager() {

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (algorithmMatches(keyType, entryAlgorithm) && delegate.getCertificateChain(targetAlias) != null) {
                arrayOf(targetAlias)
            } else {
                null
            }

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = selectIfMatching(keyType)

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = selectIfMatching(keyType)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == targetAlias) delegate.getCertificateChain(targetAlias) else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == targetAlias) delegate.getPrivateKey(targetAlias) else null

        private fun selectIfMatching(keyTypes: Array<out String>?): String? {
            if (delegate.getCertificateChain(targetAlias) == null) return null
            val matches = keyTypes.isNullOrEmpty() || keyTypes.any { algorithmMatches(it, entryAlgorithm) }
            return if (matches) targetAlias else null
        }

        private fun algorithmMatches(requested: String?, actual: String): Boolean {
            if (requested.isNullOrBlank()) return true
            val req = requested.uppercase(Locale.ROOT)
            val act = actual.uppercase(Locale.ROOT)
            if (req == act) return true
            if (act == "EC" && (req.startsWith("EC") || req == "ECDSA")) return true
            if (act == "RSA" && req.startsWith("RSA")) return true
            return false
        }
    }

    companion object {
        const val DEFAULT_ALIAS_PREFIX: String = "com.huayu.agent.hyzuku.tls."
        const val DEFAULT_CERTIFICATE_SUBJECT: String = "CN=HuayuAgent-Hyzuku"
        const val DEFAULT_RSA_KEY_SIZE_BITS: Int = 2048
        const val MIN_RSA_KEY_SIZE_BITS: Int = 2048
        const val DEFAULT_VALIDITY_YEARS: Int = 10

        const val ERR_KEYSTORE_UNAVAILABLE: String = "HYZUKU_KEYSTORE_UNAVAILABLE"
        const val ERR_KEY_MANAGER_MISSING: String = "HYZUKU_KEY_MANAGER_MISSING"
        const val ERR_TLS_PROTOCOL_UNAVAILABLE: String = "HYZUKU_TLS_PROTOCOL_UNAVAILABLE"

        private const val ALIAS_HASH_BYTES: Int = 12
        private val ALIAS_PREFIX_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
        private val PREFERRED_TLS_PROTOCOLS = listOf("TLSv1.3", "TLSv1.2", "TLS")
    }
}
