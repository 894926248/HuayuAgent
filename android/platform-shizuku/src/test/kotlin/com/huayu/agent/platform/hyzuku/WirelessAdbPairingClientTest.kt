package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbPairingClientTest {
    private val keyRef = CredentialRef("vault/hyzuku/wireless")
    private val loopbackTarget = WirelessPairingTarget(host = "127.0.0.1", port = 37123)

    @Test
    fun stateMachine_allowsCanonicalFullLifecycle() {
        val sm = WirelessPairingStateMachine()
        assertEquals(WirelessPairingState.Idle, sm.current())

        assertTrue(sm.transitionTo(WirelessPairingState.Discovering) is WirelessPairingState.Discovering)
        assertTrue(sm.transitionTo(WirelessPairingState.Pairing(loopbackTarget)) is WirelessPairingState.Pairing)
        assertTrue(sm.transitionTo(WirelessPairingState.Verifying(loopbackTarget)) is WirelessPairingState.Verifying)
        val paired = sm.transitionTo(WirelessPairingState.Paired(keyRef = keyRef, pairedAtMs = 1_000L))
        assertTrue(paired is WirelessPairingState.Paired)
        assertEquals(WirelessPairingState.Idle, sm.reset())
    }

    @Test
    fun stateMachine_allowsReconnectViaVerifying() {
        val sm = WirelessPairingStateMachine()
        sm.transitionTo(WirelessPairingState.Verifying(loopbackTarget))
        val paired = sm.transitionTo(WirelessPairingState.Paired(keyRef = keyRef, pairedAtMs = 2_000L))
        assertTrue(paired is WirelessPairingState.Paired)
    }

    @Test(expected = IllegalStateException::class)
    fun stateMachine_rejectsIdleDirectToPaired() {
        val sm = WirelessPairingStateMachine()
        sm.transitionTo(WirelessPairingState.Paired(keyRef = keyRef, pairedAtMs = 1_000L))
    }

    @Test(expected = IllegalStateException::class)
    fun stateMachine_rejectsPairingSkippingVerifying() {
        val sm = WirelessPairingStateMachine()
        sm.transitionTo(WirelessPairingState.Pairing(loopbackTarget))
        sm.transitionTo(WirelessPairingState.Paired(keyRef = keyRef, pairedAtMs = 1_000L))
    }

    @Test
    fun pairingCodeValidator_enforcesStrictSixAsciiDigits() {
        assertTrue(WirelessPairingCodeValidator.isValid("000000".toCharArray()))
        assertTrue(WirelessPairingCodeValidator.isValid("482913".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("12345".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("1234567".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("12ab56".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("123 56".toCharArray()))
        assertFalse(WirelessPairingCodeValidator.isValid("\u0661\u0662\u0663\u0664\u0665\u0666".toCharArray()))
    }

    @Test
    fun errorRedactor_stripsSecretsCodesTokensAndPemKeys() {
        val code = "654321".toCharArray()
        val raw = """
            Handshake failed pairing_code=654321 token=supersecret99 Bearer abc.def.ghi
            -----BEGIN PRIVATE KEY-----
            MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw
            -----END PRIVATE KEY-----
        """.trimIndent()
        val redacted = WirelessErrorRedactor.redact(raw, listOf(code))
        assertNotNull(redacted)
        assertFalse(redacted!!.contains("654321"))
        assertFalse(redacted.contains("supersecret99"))
        assertFalse(redacted.contains("abc.def.ghi"))
        assertFalse(redacted.contains("MIIEvQIBADAN"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun pairingRequest_toStringNeverLeaksCode_andClearZerosBuffer() {
        val secret = "918273".toCharArray()
        val request = WirelessPairingRequest(
            target = loopbackTarget,
            pairingCode = secret,
            keyRef = keyRef,
        )
        assertFalse(request.toString().contains("918273"))
        request.clearPairingCode()
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun loopbackPolicy_acceptsLoopbackAndLocal_rejectsPublicHosts() {
        assertTrue(WirelessLoopbackPolicy.isLoopbackHost("127.0.0.1"))
        assertTrue(WirelessLoopbackPolicy.isLoopbackHost("::1"))
        assertTrue(WirelessLoopbackPolicy.isLoopbackHost("localhost"))
        assertFalse(WirelessLoopbackPolicy.isLoopbackHost("192.168.1.50"))
        assertTrue(WirelessLoopbackPolicy.isLocalHost("192.168.1.50"))
        assertTrue(WirelessLoopbackPolicy.isLocalHost("10.0.0.8"))
        assertFalse(WirelessLoopbackPolicy.isLocalHost("8.8.8.8"))
        assertFalse(WirelessLoopbackPolicy.isTargetAllowed(WirelessPairingTarget("8.8.8.8", 5555), allowLocalLan = true))
        assertFalse(WirelessLoopbackPolicy.isTargetAllowed(WirelessPairingTarget("192.168.1.10", 5555), allowLocalLan = false))
    }

    @Test
    fun framedSocket_roundtripsFramesAndRejectsOversizedOrTruncated() {
        val buffer = ByteArrayOutputStream()
        val writer = FramedWirelessSocket(ByteArrayInputStream(ByteArray(0)), buffer)
        writer.writeFrame(WirelessFrame.utf8(WirelessFrameType.PAIR_HANDSHAKE, "ack"))
        writer.writeFrame(WirelessFrame.utf8(WirelessFrameType.VERIFY_UID, "2000|hyzuku-wireless-adb/1"))
        writer.close()
        writer.close() // idempotent
        assertTrue(writer.isClosed)

        val reader = FramedWirelessSocket(ByteArrayInputStream(buffer.toByteArray()), ByteArrayOutputStream())
        val first = reader.readFrame()
        val second = reader.readFrame()
        assertEquals(WirelessFrameType.PAIR_HANDSHAKE, first.type)
        assertEquals("ack", first.payloadAsUtf8())
        assertEquals(WirelessFrameType.VERIFY_UID, second.type)
        assertEquals("2000|hyzuku-wireless-adb/1", second.payloadAsUtf8())

        // Oversized length rejected
        val badBytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(WirelessFrame.MAX_FRAME_PAYLOAD_BYTES + 1)
                writeByte(WirelessFrameType.ERROR.wireId.toInt())
            }
        }.toByteArray()
        val badReader = FramedWirelessSocket(ByteArrayInputStream(badBytes), ByteArrayOutputStream())
        val oversizedRejected = runCatching { badReader.readFrame() }.isFailure
        assertTrue(oversizedRejected)

        // Truncated payload throws EOFException
        val truncatedBytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(10)
                writeByte(WirelessFrameType.SHELL_OUTPUT.wireId.toInt())
                write("hi".toByteArray())
            }
        }.toByteArray()
        val truncatedReader = FramedWirelessSocket(ByteArrayInputStream(truncatedBytes), ByteArrayOutputStream())
        val truncatedError = runCatching { truncatedReader.readFrame() }.exceptionOrNull()
        assertTrue(truncatedError is EOFException)
    }

    @Test
    fun nsdDiscoveryHelper_normalizesTypesAndStopsOnTimeout() = runTest {
        val stopCalls = AtomicInteger(0)
        var capturedType: String? = null
        val backend = object : WirelessNsdBackend {
            override fun startDiscovery(
                serviceType: String,
                onFound: (WirelessPairingTarget) -> Unit,
                onError: (Int) -> Unit,
            ): NsdDiscoveryHandle {
                capturedType = serviceType
                return NsdDiscoveryHandle { stopCalls.incrementAndGet() }
            }
        }
        val helper = WirelessAdbNsdDiscoveryHelper(backend)
        val result = helper.discoverPairingTarget(timeoutMs = 250L)
        assertNull(result)
        assertEquals("_adb-tls-pairing._tcp.", capturedType)
        assertEquals(1, stopCalls.get())
    }

    @Test
    fun nsdDiscoveryHelper_returnsConnectTargetAndStopsImmediately() = runTest {
        val stopCalls = AtomicInteger(0)
        var capturedType: String? = null
        val backend = object : WirelessNsdBackend {
            override fun startDiscovery(
                serviceType: String,
                onFound: (WirelessPairingTarget) -> Unit,
                onError: (Int) -> Unit,
            ): NsdDiscoveryHandle {
                capturedType = serviceType
                onFound(WirelessPairingTarget("127.0.0.1", 41234, serviceName = "adb-connect"))
                return NsdDiscoveryHandle { stopCalls.incrementAndGet() }
            }
        }
        val helper = WirelessAdbNsdDiscoveryHelper(backend)
        val found = helper.discoverConnectTarget(timeoutMs = 1_000L)
        assertNotNull(found)
        assertEquals("_adb-tls-connect._tcp.", capturedType)
        assertEquals(41234, found!!.port)
        assertEquals(1, stopCalls.get())
    }

    @Test
    fun defaultClient_rejectsInvalidCodeWithoutOpeningSocket_andClearsCode() = runTest {
        val opened = AtomicBoolean(false)
        val client = DefaultWirelessAdbPairingClient(
            transportFactory = { _, _, _ ->
                opened.set(true)
                error("should not open socket")
            },
        )
        val badCode = "12ab56".toCharArray()
        val req = WirelessPairingRequest(loopbackTarget, badCode, keyRef)
        val state = client.pair(req)
        assertTrue(state is WirelessPairingState.Failed)
        assertEquals(
            WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
            (state as WirelessPairingState.Failed).reasonCode,
        )
        assertFalse(opened.get())
        assertTrue(badCode.all { it == '\u0000' })
    }

    @Test
    fun defaultClient_failsClosedWhenSpake2Unbound_andClearsCode() = runTest {
        val opened = AtomicBoolean(false)
        val client = DefaultWirelessAdbPairingClient(
            transportFactory = { _, _, _ ->
                opened.set(true)
                error("should not open socket")
            },
            pairingTransportFactory = { _, _, _ ->
                opened.set(true)
                error("should not open pairing socket")
            },
            spake2SessionFactory = UnboundSpake2SessionFactory,
        )
        val code = "135790".toCharArray()
        val state = client.pair(WirelessPairingRequest(loopbackTarget, code, keyRef))
        assertTrue(state is WirelessPairingState.Failed)
        assertEquals(
            WirelessAdbPairingClient.REASON_SPAKE2_UNBOUND,
            (state as WirelessPairingState.Failed).reasonCode,
        )
        assertFalse(opened.get())
        assertTrue(code.all { it == '\u0000' })
    }

    @Test
    fun defaultClient_fullPairVerifyExecuteAndIdempotentDispose() = runTest {
        val pairingTransport = FakeAdbPairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(7, 8, 9)),
                    AdbPairingPacket.peerInfo(xorBytes(PeerInfo.deviceGuid("device-guid-1").encode(), 0x33)),
                ),
            ),
        )
        val fakeTransport = FakeWirelessTransport(
            replies = ArrayDeque(
                listOf(
                    WirelessFrame.utf8(WirelessFrameType.VERIFY_UID, "2000|hyzuku-wireless-adb/1"),
                    WirelessFrame.utf8(WirelessFrameType.SHELL_OUTPUT, "0\nhello-world"),
                ),
            ),
        )
        val client = DefaultWirelessAdbPairingClient(
            transportFactory = { _, _, _ -> fakeTransport },
            pairingTransportFactory = { _, _, _ -> pairingTransport },
            spake2SessionFactory = TestSpake2SessionFactory(),
            localPeerInfoProvider = { PeerInfo.rsaPublicKey("LOCAL-PUBKEY".toByteArray()) },
            clockMs = { 5_000L },
        )
        val code = "135790".toCharArray()
        val state = client.pair(WirelessPairingRequest(loopbackTarget, code, keyRef))
        assertTrue(state is WirelessPairingState.Paired)
        assertEquals(2000, (state as WirelessPairingState.Paired).shellUid)
        assertTrue(code.all { it == '\u0000' })
        assertEquals(1, pairingTransport.closeCount.get())
        assertEquals(AdbPairingPacketType.SPAKE2_MSG, pairingTransport.sentPackets[0].header.type)
        assertEquals(AdbPairingPacketType.PEER_INFO, pairingTransport.sentPackets[1].header.type)
        assertEquals(PeerInfo.FRAME_SIZE, pairingTransport.sentPackets[1].payloadSize)

        val exec = client.executeShell("echo", listOf("hello-world"), timeoutMs = 2_000L, maxOutputBytes = 5)
        assertEquals(0, exec.exitCode)
        assertEquals("hello", exec.stdout)
        assertTrue(exec.truncated)

        client.dispose()
        client.dispose() // idempotent
        assertEquals(WirelessPairingState.Idle, client.currentState())
        assertFalse(fakeTransport.isConnected)
        assertEquals(1, fakeTransport.closeCount.get())
    }

    @Test
    fun defaultClient_failsClosedOnVerifyUidMismatch() = runTest {
        val pairingTransport = FakeAdbPairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(7, 8, 9)),
                    AdbPairingPacket.peerInfo(xorBytes(PeerInfo.deviceGuid("device-guid-2").encode(), 0x33)),
                ),
            ),
        )
        val fakeTransport = FakeWirelessTransport(
            replies = ArrayDeque(
                listOf(
                    WirelessFrame.utf8(WirelessFrameType.VERIFY_UID, "1000|hyzuku-wireless-adb/1"),
                ),
            ),
        )
        val client = DefaultWirelessAdbPairingClient(
            transportFactory = { _, _, _ -> fakeTransport },
            pairingTransportFactory = { _, _, _ -> pairingTransport },
            spake2SessionFactory = TestSpake2SessionFactory(),
        )
        val state = client.pair(WirelessPairingRequest(loopbackTarget, "135790".toCharArray(), keyRef))
        assertTrue(state is WirelessPairingState.Failed)
        assertEquals(
            WirelessAdbPairingClient.REASON_VERIFY_FAILED,
            (state as WirelessPairingState.Failed).reasonCode,
        )
        assertEquals(1, fakeTransport.closeCount.get())
    }

    @Test
    fun defaultClient_redactsPairingCodeOnHandshakeError() = runTest {
        val pairingTransport = FakeAdbPairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(7, 8, 9)),
                ),
            ),
        )
        val client = DefaultWirelessAdbPairingClient(
            transportFactory = { _, _, _ -> error("verify should not run") },
            pairingTransportFactory = { _, _, _ -> pairingTransport },
            spake2SessionFactory = TestSpake2SessionFactory(
                rejectMessage = "rejected pairing_code=246810 token=xyz999",
            ),
        )
        val code = "246810".toCharArray()
        val state = client.pair(WirelessPairingRequest(loopbackTarget, code, keyRef))
        assertTrue(state is WirelessPairingState.Failed)
        val failed = state as WirelessPairingState.Failed
        assertFalse(failed.detail.orEmpty().contains("246810"))
        assertFalse(failed.detail.orEmpty().contains("xyz999"))
        assertFalse(failed.toString().contains("246810"))
        assertTrue(code.all { it == '\u0000' })
    }

    private class TestSpake2SessionFactory(
        private val rejectMessage: String? = null,
    ) : Spake2SessionFactory {
        override fun create(pairingCode: CharArray, tlsKeyingMaterial: ByteArray): Spake2Session =
            object : Spake2Session {
                override var isCipherReady: Boolean = false

                override fun generatePublicMessage(): ByteArray {
                    if (rejectMessage != null) {
                        throw AdbPairingProtocolException(
                            reasonCode = AdbPairingErrorCodes.ERR_SPAKE2_HANDSHAKE_FAILED,
                            detail = rejectMessage,
                        )
                    }
                    return byteArrayOf(1, 2, 3)
                }

                override fun processPeerMessage(peerMessage: ByteArray): Boolean {
                    isCipherReady = peerMessage.isNotEmpty()
                    return isCipherReady
                }

                override fun encryptPeerInfo(plaintext: ByteArray): ByteArray = xorBytes(plaintext, 0x33)

                override fun decryptPeerInfo(ciphertext: ByteArray): ByteArray = xorBytes(ciphertext, 0x33)

                override fun close() {
                    isCipherReady = false
                }
            }
    }

    private class FakeAdbPairingTransport(
        private val replies: ArrayDeque<AdbPairingPacket>,
    ) : AdbPairingTransport {
        val sentPackets = mutableListOf<AdbPairingPacket>()
        val closeCount = AtomicInteger(0)
        private val closed = AtomicBoolean(false)

        override val isConnected: Boolean
            get() = !closed.get()

        override fun exportKeyingMaterial(label: String, context: ByteArray?, length: Int): ByteArray =
            ByteArray(length) { 0x42 }

        override fun sendPacket(packet: AdbPairingPacket) {
            if (closed.get()) throw IOException("closed")
            sentPackets.add(packet)
        }

        override fun receivePacket(timeoutMs: Long): AdbPairingPacket {
            if (closed.get()) throw IOException("closed")
            return replies.removeFirstOrNull() ?: throw EOFException("no more replies")
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                closeCount.incrementAndGet()
            }
        }
    }

    private companion object {
        fun xorBytes(input: ByteArray, mask: Int): ByteArray =
            ByteArray(input.size) { i -> (input[i].toInt() xor mask).toByte() }
    }

    private class FakeWirelessTransport(
        private val replies: ArrayDeque<WirelessFrame>,
    ) : WirelessSocketTransport {
        val sentFrames = mutableListOf<WirelessFrame>()
        val closeCount = AtomicInteger(0)
        private val closed = AtomicBoolean(false)

        override val isConnected: Boolean
            get() = !closed.get()

        override fun sendFrame(frame: WirelessFrame) {
            if (closed.get()) throw IOException("closed")
            sentFrames.add(frame)
        }

        override fun receiveFrame(timeoutMs: Long): WirelessFrame {
            if (closed.get()) throw IOException("closed")
            return replies.removeFirstOrNull() ?: throw EOFException("no more replies")
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                closeCount.incrementAndGet()
            }
        }
    }
}
