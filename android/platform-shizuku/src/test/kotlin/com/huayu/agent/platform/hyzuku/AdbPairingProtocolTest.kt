package com.huayu.agent.platform.hyzuku

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPairingProtocolTest {

    @Test
    fun headerEncodeDecode_matchesAospBigEndianWireFormat() {
        val spake2Header = PairingPacketHeader(
            version = AdbPairingPacketCodec.PROTOCOL_VERSION,
            type = AdbPairingPacketType.SPAKE2_MSG,
            payloadSize = 64,
        )
        val encodedSpake2 = AdbPairingPacketCodec.encodeHeader(spake2Header)
        assertArrayEquals(
            byteArrayOf(1, 0, 0, 0, 0, 64),
            encodedSpake2,
        )
        assertEquals(spake2Header, AdbPairingPacketCodec.decodeHeader(encodedSpake2))

        val peerInfoHeader = PairingPacketHeader(
            version = AdbPairingPacketCodec.PROTOCOL_VERSION,
            type = AdbPairingPacketType.PEER_INFO,
            payloadSize = PeerInfo.FRAME_SIZE,
        )
        val encodedPeerInfo = AdbPairingPacketCodec.encodeHeader(peerInfoHeader)
        assertArrayEquals(
            byteArrayOf(1, 1, 0, 0, 0x20, 0x00),
            encodedPeerInfo,
        )
        assertEquals(peerInfoHeader, AdbPairingPacketCodec.decodeHeader(encodedPeerInfo))
    }

    @Test
    fun headerDecode_rejectsBadLengthVersionTypeAndOversizedPayload() {
        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_HEADER_SIZE) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(1, 0, 0, 0, 1))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_HEADER_SIZE) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(1, 0, 0, 0, 0, 1, 0))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_UNSUPPORTED_VERSION) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(0, 0, 0, 0, 0, 4))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_UNSUPPORTED_VERSION) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(2, 0, 0, 0, 0, 4))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_UNKNOWN_PACKET_TYPE) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(1, 2, 0, 0, 0, 4))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_UNKNOWN_PACKET_TYPE) {
            AdbPairingPacketCodec.decodeHeader(byteArrayOf(1, 0xFF.toByte(), 0, 0, 0, 4))
        }
        // payloadSize = 16385 (> MAX_PAYLOAD_SIZE = 16384)
        val oversized = byteArrayOf(1, 0, 0, 0, 0x40, 0x01)
        assertProtocolError(AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE) {
            AdbPairingPacketCodec.decodeHeader(oversized)
        }
        // High-bit u32 payloadSize (0x8000_0001)
        val highBit = byteArrayOf(1, 0, 0x80.toByte(), 0, 0, 1)
        assertProtocolError(AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE) {
            AdbPairingPacketCodec.decodeHeader(highBit)
        }
    }

    @Test
    fun packetCodec_roundTripsAndRejectsOversizedBeforeAllocationOrTruncated() {
        val out = ByteArrayOutputStream()
        val msgPayload = "spake2-public-msg-bytes".toByteArray(StandardCharsets.UTF_8)
        val packet = AdbPairingPacket.spake2Msg(msgPayload)
        assertFalse(packet.toString().contains("spake2-public-msg-bytes"))

        AdbPairingPacketCodec.writePacket(out, packet)
        val decoded = AdbPairingPacketCodec.readPacket(ByteArrayInputStream(out.toByteArray()))
        assertEquals(AdbPairingPacketType.SPAKE2_MSG, decoded.header.type)
        assertEquals(AdbPairingPacketCodec.PROTOCOL_VERSION, decoded.header.version)
        assertArrayEquals(msgPayload, decoded.copyPayload())

        // Oversized header in stream fails with ERR_PAYLOAD_TOO_LARGE without needing payload bytes.
        val oversizedStream = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeByte(1)
                writeByte(0)
                writeInt(AdbPairingPacketCodec.MAX_PAYLOAD_SIZE + 1)
            }
        }.toByteArray()
        assertProtocolError(AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE) {
            AdbPairingPacketCodec.readPacket(ByteArrayInputStream(oversizedStream))
        }

        // Truncated payload throws EOFException.
        val truncatedStream = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeByte(1)
                writeByte(0)
                writeInt(16)
                writeByte(0x11)
            }
        }.toByteArray()
        val eof = runCatching {
            AdbPairingPacketCodec.readPacket(ByteArrayInputStream(truncatedStream))
        }.exceptionOrNull()
        assertTrue(eof is EOFException)
    }

    @Test
    fun peerInfo_encodesFixed8192ZeroPaddedFrameAndRedactsToString() {
        val guid = PeerInfo.deviceGuid("adb-device-guid-42")
        val encoded = guid.encode()
        assertEquals(PeerInfo.FRAME_SIZE, encoded.size)
        assertEquals(PeerInfoType.ADB_DEVICE_GUID.wireId, encoded[0])
        assertTrue(encoded.copyOfRange(1 + "adb-device-guid-42".length, encoded.size).all { it == 0.toByte() })
        assertFalse(guid.toString().contains("adb-device-guid-42"))

        val decoded = PeerInfo.decode(encoded)
        assertEquals(PeerInfoType.ADB_DEVICE_GUID, decoded.type)
        assertEquals("adb-device-guid-42", decoded.dataAsUtf8())

        val pubKey = PeerInfo.rsaPublicKey("ssh-rsa AAAA-SECRET-KEY-TEST".toByteArray(StandardCharsets.UTF_8))
        val pubEncoded = pubKey.encode()
        assertEquals(PeerInfo.FRAME_SIZE, pubEncoded.size)
        assertEquals(PeerInfoType.ADB_RSA_PUB_KEY.wireId, pubEncoded[0])
        assertFalse(pubKey.toString().contains("SECRET-KEY-TEST"))
        assertEquals("ssh-rsa AAAA-SECRET-KEY-TEST", PeerInfo.decode(pubEncoded).dataAsUtf8())

        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_PEER_INFO) {
            PeerInfo.decode(ByteArray(PeerInfo.FRAME_SIZE - 1))
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_PEER_INFO) {
            PeerInfo.decode(ByteArray(PeerInfo.FRAME_SIZE + 1))
        }
        val badType = ByteArray(PeerInfo.FRAME_SIZE).apply { this[0] = 9 }
        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_PEER_INFO) {
            PeerInfo.decode(badType)
        }
        assertProtocolError(AdbPairingErrorCodes.ERR_INVALID_PEER_INFO) {
            PeerInfo.rsaPublicKey(ByteArray(PeerInfo.DATA_SIZE + 1))
        }
    }

    @Test
    fun protocolRunner_failsClosedWhenSpake2Unbound() {
        val transport = FakePairingTransport()
        val runner = AdbPairingProtocolRunner(UnboundSpake2SessionFactory)
        val code = "482913".toCharArray()
        val result = runner.execute(transport, code, PeerInfo.rsaPublicKey(byteArrayOf(1, 2, 3)), 5_000L)
        assertTrue(result is AdbPairingResult.Failure)
        assertEquals(AdbPairingErrorCodes.ERR_SPAKE2_UNBOUND, (result as AdbPairingResult.Failure).reasonCode)
        assertEquals(0, transport.sentPackets.size)
    }

    @Test
    fun protocolRunner_failsClosedWhenKeyingMaterialMissing() {
        val transport = FakePairingTransport(failKeyingMaterial = true)
        val runner = AdbPairingProtocolRunner(TestOnlySpake2Factory())
        val result = runner.execute(transport, "482913".toCharArray(), PeerInfo.rsaPublicKey(byteArrayOf(1)), 5_000L)
        assertTrue(result is AdbPairingResult.Failure)
        assertEquals(
            AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
            (result as AdbPairingResult.Failure).reasonCode,
        )
    }

    @Test
    fun protocolRunner_completesHandshakeExchangesEncryptedPeerInfoAndClosesSession() {
        val sessionClosed = AtomicBoolean(false)
        val peerInfoFrame = PeerInfo.deviceGuid("hyzuku-peer-guid-01").encode()
        val encryptedPeerInfo = xorBytes(peerInfoFrame, 0x5A)
        val transport = FakePairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(10, 20, 30)),
                    AdbPairingPacket.peerInfo(encryptedPeerInfo),
                ),
            ),
        )
        val runner = AdbPairingProtocolRunner(
            TestOnlySpake2Factory(onClose = { sessionClosed.set(true) }),
        )
        val result = runner.execute(
            transport = transport,
            pairingCode = "314159".toCharArray(),
            localPeerInfo = PeerInfo.rsaPublicKey("LOCAL-RSA-KEY".toByteArray(StandardCharsets.UTF_8)),
            timeoutMs = 5_000L,
        )
        assertTrue(result is AdbPairingResult.Success)
        val ok = result as AdbPairingResult.Success
        assertEquals(PeerInfoType.ADB_DEVICE_GUID, ok.peerInfo.type)
        assertEquals("hyzuku-peer-guid-01", ok.peerGuid)
        assertEquals(2, transport.sentPackets.size)
        assertEquals(AdbPairingPacketType.SPAKE2_MSG, transport.sentPackets[0].header.type)
        assertEquals(AdbPairingPacketType.PEER_INFO, transport.sentPackets[1].header.type)
        assertEquals(PeerInfo.FRAME_SIZE, transport.sentPackets[1].payloadSize)
        assertTrue(sessionClosed.get())
    }

    @Test
    fun protocolRunner_rejectsWrongPacketTypeBadSpake2DecryptErrorAndEmptyGuid() {
        // Wrong packet type during SPAKE2 exchange
        val wrongTypeTransport = FakePairingTransport(
            replies = ArrayDeque(listOf(AdbPairingPacket.peerInfo(ByteArray(PeerInfo.FRAME_SIZE)))),
        )
        val wrongTypeRes = AdbPairingProtocolRunner(TestOnlySpake2Factory()).execute(
            wrongTypeTransport,
            "123456".toCharArray(),
            PeerInfo.rsaPublicKey(byteArrayOf(1)),
            5_000L,
        )
        assertEquals(
            AdbPairingErrorCodes.ERR_UNEXPECTED_PACKET_TYPE,
            (wrongTypeRes as AdbPairingResult.Failure).reasonCode,
        )

        // Rejected SPAKE2 peer message
        val badSpake2Transport = FakePairingTransport(
            replies = ArrayDeque(listOf(AdbPairingPacket.spake2Msg(byteArrayOf(1)))),
        )
        val badSpake2Res = AdbPairingProtocolRunner(TestOnlySpake2Factory(acceptPeer = false)).execute(
            badSpake2Transport,
            "123456".toCharArray(),
            PeerInfo.rsaPublicKey(byteArrayOf(1)),
            5_000L,
        )
        assertEquals(
            AdbPairingErrorCodes.ERR_SPAKE2_HANDSHAKE_FAILED,
            (badSpake2Res as AdbPairingResult.Failure).reasonCode,
        )

        // Decryption failure on PeerInfo
        val badDecryptTransport = FakePairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(10, 20)),
                    AdbPairingPacket.peerInfo(ByteArray(PeerInfo.FRAME_SIZE)),
                ),
            ),
        )
        val badDecryptRes = AdbPairingProtocolRunner(TestOnlySpake2Factory(failDecrypt = true)).execute(
            badDecryptTransport,
            "123456".toCharArray(),
            PeerInfo.rsaPublicKey(byteArrayOf(1)),
            5_000L,
        )
        assertEquals(
            AdbPairingErrorCodes.ERR_PEER_INFO_DECRYPT_FAILED,
            (badDecryptRes as AdbPairingResult.Failure).reasonCode,
        )

        // Empty ADB_DEVICE_GUID
        val emptyGuidTransport = FakePairingTransport(
            replies = ArrayDeque(
                listOf(
                    AdbPairingPacket.spake2Msg(byteArrayOf(10, 20)),
                    AdbPairingPacket.peerInfo(xorBytes(PeerInfo.deviceGuid("   ").encode(), 0x5A)),
                ),
            ),
        )
        val emptyGuidRes = AdbPairingProtocolRunner(TestOnlySpake2Factory()).execute(
            emptyGuidTransport,
            "123456".toCharArray(),
            PeerInfo.rsaPublicKey(byteArrayOf(1)),
            5_000L,
        )
        assertEquals(
            AdbPairingErrorCodes.ERR_EMPTY_PEER_GUID,
            (emptyGuidRes as AdbPairingResult.Failure).reasonCode,
        )
        assertNull(emptyGuidRes.detail?.takeIf { it.contains("123456") })
    }

    private fun assertProtocolError(expectedCode: String, block: () -> Unit) {
        val err = runCatching(block).exceptionOrNull()
        assertTrue("Expected AdbPairingProtocolException($expectedCode), got $err", err is AdbPairingProtocolException)
        assertEquals(expectedCode, (err as AdbPairingProtocolException).reasonCode)
    }

    private class TestOnlySpake2Factory(
        private val acceptPeer: Boolean = true,
        private val failDecrypt: Boolean = false,
        private val onClose: () -> Unit = {},
    ) : Spake2SessionFactory {
        override fun create(pairingCode: CharArray, tlsKeyingMaterial: ByteArray): Spake2Session =
            object : Spake2Session {
                override var isCipherReady: Boolean = false

                override fun generatePublicMessage(): ByteArray = byteArrayOf(1, 2, 3, 4)

                override fun processPeerMessage(peerMessage: ByteArray): Boolean {
                    isCipherReady = acceptPeer && peerMessage.isNotEmpty()
                    return isCipherReady
                }

                override fun encryptPeerInfo(plaintext: ByteArray): ByteArray = xorBytes(plaintext, 0x5A)

                override fun decryptPeerInfo(ciphertext: ByteArray): ByteArray {
                    if (failDecrypt) {
                        throw AdbPairingProtocolException(
                            reasonCode = AdbPairingErrorCodes.ERR_PEER_INFO_DECRYPT_FAILED,
                            detail = "AEAD tag mismatch",
                        )
                    }
                    return xorBytes(ciphertext, 0x5A)
                }

                override fun close() {
                    isCipherReady = false
                    onClose()
                }
            }
    }

    private class FakePairingTransport(
        private val replies: ArrayDeque<AdbPairingPacket> = ArrayDeque(),
        private val failKeyingMaterial: Boolean = false,
    ) : AdbPairingTransport {
        val sentPackets = mutableListOf<AdbPairingPacket>()
        val closeCount = AtomicInteger(0)
        private val closed = AtomicBoolean(false)

        override val isConnected: Boolean
            get() = !closed.get()

        override fun exportKeyingMaterial(label: String, context: ByteArray?, length: Int): ByteArray {
            if (failKeyingMaterial) {
                throw AdbPairingProtocolException(
                    reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                    detail = "export unavailable",
                )
            }
            return ByteArray(length) { it.toByte() }
        }

        override fun sendPacket(packet: AdbPairingPacket) {
            if (closed.get()) throw IOException("closed")
            sentPackets.add(packet)
        }

        override fun receivePacket(timeoutMs: Long): AdbPairingPacket {
            if (closed.get()) throw IOException("closed")
            return replies.removeFirstOrNull() ?: throw EOFException("no more pairing packets")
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
}
