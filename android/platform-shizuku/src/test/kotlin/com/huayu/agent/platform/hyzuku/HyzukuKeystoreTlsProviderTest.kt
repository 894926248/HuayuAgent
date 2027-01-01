package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HyzukuKeystoreTlsProviderTest {

    private val defaultKeyRef = CredentialRef("vault/hyzuku/wireless")

    @Test
    fun resolveAlias_isDeterministicAndDistinctPerCredentialRef() {
        val provider = HyzukuKeystoreTlsProvider(
            keyStoreBackend = FailingKeyStoreBackend(),
            fallbackFactory = SystemDefaultTlsContextFactory(),
        )
        val first = provider.resolveAlias(defaultKeyRef)
        val second = provider.resolveAlias(defaultKeyRef)
        val other = provider.resolveAlias(CredentialRef("vault/hyzuku/other"))

        assertEquals(first, second)
        assertNotEquals(first, other)
        assertTrue(first.startsWith(HyzukuKeystoreTlsProvider.DEFAULT_ALIAS_PREFIX))
        assertFalse(first.contains("vault/hyzuku"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun resolveAlias_rejectsSecretLikeCredentialRef() {
        val provider = HyzukuKeystoreTlsProvider(
            keyStoreBackend = FailingKeyStoreBackend(),
            fallbackFactory = SystemDefaultTlsContextFactory(),
        )
        provider.resolveAlias(CredentialRef("-----BEGIN PRIVATE KEY-----abc"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun systemDefaultFallback_rejectsSecretLikeCredentialRef() {
        val fallback = SystemDefaultTlsContextFactory()
        fallback.createContext(CredentialRef("Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"))
    }

    @Test
    fun createContext_usesFallbackWhenAndroidKeyStoreUnavailable() {
        val expectedContext = SSLContext.getDefault()
        val fallbackCalls = AtomicInteger(0)
        val provider = HyzukuKeystoreTlsProvider(
            keyAlgorithm = HyzukuKeyAlgorithm.EC,
            keyStoreBackend = FailingKeyStoreBackend(),
            fallbackFactory = TlsContextFactory {
                fallbackCalls.incrementAndGet()
                expectedContext
            },
        )

        val actual = provider.createContext(defaultKeyRef)
        assertSame(expectedContext, actual)
        assertEquals(1, fallbackCalls.get())
    }

    @Test
    fun createContext_withoutFallbackThrowsRedactedHyzukuTlsException() {
        val provider = HyzukuKeystoreTlsProvider(
            keyAlgorithm = HyzukuKeyAlgorithm.RSA,
            rsaKeySizeBits = 2048,
            keyStoreBackend = FailingKeyStoreBackend(
                message = "KeyStore boom pairing_code=654321 token=secret99",
            ),
            fallbackFactory = null,
        )

        val thrown = runCatching { provider.createContext(defaultKeyRef) }.exceptionOrNull()
        assertTrue(thrown is HyzukuTlsException)
        val tlsError = thrown as HyzukuTlsException
        assertEquals(HyzukuKeystoreTlsProvider.ERR_KEYSTORE_UNAVAILABLE, tlsError.reasonCode)
        assertFalse(tlsError.message.orEmpty().contains("654321"))
        assertFalse(tlsError.message.orEmpty().contains("secret99"))
    }

    @Test
    fun createContext_supportsBackendKeyGenerationAndAvoidsRegeneratingExistingAlias() {
        val ensureCalls = AtomicInteger(0)
        var capturedAlgorithm: HyzukuKeyAlgorithm? = null
        var capturedRsaBits: Int? = null
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }

        val backend = object : HyzukuKeyStoreBackend {
            override fun loadKeyStore(): KeyStore = store

            override fun ensureKeyPair(
                keyStore: KeyStore,
                alias: String,
                algorithm: HyzukuKeyAlgorithm,
                rsaKeySizeBits: Int,
                certificateSubject: String,
                validityYears: Int,
            ) {
                ensureCalls.incrementAndGet()
                capturedAlgorithm = algorithm
                capturedRsaBits = rsaKeySizeBits
            }
        }

        val provider = HyzukuKeystoreTlsProvider(
            keyAlgorithm = HyzukuKeyAlgorithm.RSA,
            rsaKeySizeBits = 3072,
            keyStoreBackend = backend,
        )

        val ctx1 = provider.createContext(defaultKeyRef)
        val ctx2 = provider.createContext(defaultKeyRef)

        assertTrue(ctx1.protocol.startsWith("TLS"))
        assertTrue(ctx2.protocol.startsWith("TLS"))
        assertEquals(2, ensureCalls.get())
        assertEquals(HyzukuKeyAlgorithm.RSA, capturedAlgorithm)
        assertEquals(3072, capturedRsaBits)
        assertFalse(provider.hasIdentity(defaultKeyRef))
        assertFalse(provider.deleteIdentity(defaultKeyRef))
        assertNull(provider.certificateFingerprintSha256(defaultKeyRef))
    }

    @Test
    fun defaultPairingClient_constructorAcceptsTlsContextFactory() = runTest {
        val factoryInvoked = AtomicBoolean(false)
        val factory = TlsContextFactory {
            factoryInvoked.set(true)
            SSLContext.getDefault()
        }
        val client = DefaultWirelessAdbPairingClient(
            tlsContextFactory = factory,
            allowLocalLan = false,
        )

        // Rejected before touching TLS socket when host is outside loopback policy.
        val code = "123456".toCharArray()
        val result = client.pair(
            WirelessPairingRequest(
                target = WirelessPairingTarget("192.168.1.25", 37123),
                pairingCode = code,
                keyRef = defaultKeyRef,
            ),
        )
        assertTrue(result is WirelessPairingState.Failed)
        assertEquals(
            WirelessAdbPairingClient.REASON_TARGET_REJECTED,
            (result as WirelessPairingState.Failed).reasonCode,
        )
        assertFalse(factoryInvoked.get())
        assertTrue(code.all { it == '\u0000' })
    }

    @Test
    fun asWirelessTransportFactory_invokesTlsFactoryOnConnectAttempt() {
        val calls = AtomicInteger(0)
        val transportFactory = TlsContextFactory {
            calls.incrementAndGet()
            throw IOException("simulated keystore refusal")
        }.asWirelessTransportFactory(allowLocalLan = true)

        val err = runCatching {
            transportFactory.open(
                target = WirelessPairingTarget("127.0.0.1", 1),
                keyRef = defaultKeyRef,
                timeoutMs = 100L,
            )
        }.exceptionOrNull()

        assertTrue(err is IOException)
        assertEquals(1, calls.get())
    }

    private class FailingKeyStoreBackend(
        private val message: String = "AndroidKeyStore unavailable in JVM test",
    ) : HyzukuKeyStoreBackend {
        override fun loadKeyStore(): KeyStore = throw IllegalStateException(message)

        override fun ensureKeyPair(
            keyStore: KeyStore,
            alias: String,
            algorithm: HyzukuKeyAlgorithm,
            rsaKeySizeBits: Int,
            certificateSubject: String,
            validityYears: Int,
        ) = throw IllegalStateException(message)
    }
}
