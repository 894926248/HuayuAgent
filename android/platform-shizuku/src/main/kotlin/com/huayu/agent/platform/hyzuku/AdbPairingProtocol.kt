package com.huayu.agent.platform.hyzuku

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Structured error codes for the AOSP `libadb` Wireless Debugging pairing protocol layer.
 * All errors fail closed; messages must never include pairing codes, SPAKE2 keys, or private keys.
 */
object AdbPairingErrorCodes {
    const val ERR_INVALID_HEADER_SIZE: String = "ADB_PAIRING_INVALID_HEADER_SIZE"
    const val ERR_UNSUPPORTED_VERSION: String = "ADB_PAIRING_UNSUPPORTED_VERSION"
    const val ERR_UNKNOWN_PACKET_TYPE: String = "ADB_PAIRING_UNKNOWN_PACKET_TYPE"
    const val ERR_PAYLOAD_TOO_LARGE: String = "ADB_PAIRING_PAYLOAD_TOO_LARGE"
    const val ERR_INVALID_PEER_INFO: String = "ADB_PAIRING_INVALID_PEER_INFO"
    const val ERR_SPAKE2_UNBOUND: String = "ADB_PAIRING_SPAKE2_UNBOUND"
    const val ERR_SPAKE2_HANDSHAKE_FAILED: String = "ADB_PAIRING_SPAKE2_FAILED"
    const val ERR_PEER_INFO_ENCRYPT_FAILED: String = "ADB_PAIRING_PEER_INFO_ENCRYPT_FAILED"
    const val ERR_PEER_INFO_DECRYPT_FAILED: String = "ADB_PAIRING_PEER_INFO_DECRYPT_FAILED"
    const val ERR_UNEXPECTED_PACKET_TYPE: String = "ADB_PAIRING_UNEXPECTED_PACKET_TYPE"
    const val ERR_EMPTY_PEER_GUID: String = "ADB_PAIRING_EMPTY_PEER_GUID"
    const val ERR_MISSING_KEYING_MATERIAL: String = "ADB_PAIRING_MISSING_KEYING_MATERIAL"
    const val ERR_PROTOCOL_VIOLATION: String = "ADB_PAIRING_PROTOCOL_VIOLATION"
}

/**
 * Redacted protocol exception raised on wire framing or cryptographic state violations.
 */
class AdbPairingProtocolException(
    val reasonCode: String,
    detail: String? = null,
    cause: Throwable? = null,
) : IOException(
    WirelessErrorRedactor.redact(detail) ?: reasonCode,
    cause,
)

/**
 * AOSP `libadb` `PairingPacketHeader::Type` wire identifiers.
 */
enum class AdbPairingPacketType(val wireId: Byte) {
    SPAKE2_MSG(0),
    PEER_INFO(1),
    ;

    companion object {
        fun fromWireId(id: Byte): AdbPairingPacketType? =
            entries.firstOrNull { it.wireId == id }
    }
}

/**
 * AOSP `libadb` pairing packet header (6 bytes, big-endian / network byte order):
 * `[version: u8 = 1][type: u8][payloadSize: u32]`.
 */
data class PairingPacketHeader(
    val version: Int = AdbPairingPacketCodec.PROTOCOL_VERSION,
    val type: AdbPairingPacketType,
    val payloadSize: Int,
) {
    init {
        if (version != AdbPairingPacketCodec.PROTOCOL_VERSION) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_UNSUPPORTED_VERSION,
                detail = "Unsupported pairing packet version: $version",
            )
        }
        if (payloadSize < 0 || payloadSize > AdbPairingPacketCodec.MAX_PAYLOAD_SIZE) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE,
                detail = "Invalid pairing payload size: $payloadSize (max ${AdbPairingPacketCodec.MAX_PAYLOAD_SIZE})",
            )
        }
    }
}

/**
 * AOSP `libadb` pairing packet carrying a validated [PairingPacketHeader] and opaque payload bytes.
 * Security invariant: [toString] never emits raw payload bytes (SPAKE2 messages or peer keys).
 */
class AdbPairingPacket(
    val header: PairingPacketHeader,
    payload: ByteArray,
) {
    private val rawPayload: ByteArray = payload.copyOf()

    init {
        if (rawPayload.size != header.payloadSize) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_PROTOCOL_VIOLATION,
                detail = "Header payloadSize (${header.payloadSize}) does not match actual size (${rawPayload.size})",
            )
        }
    }

    val payloadSize: Int
        get() = rawPayload.size

    fun copyPayload(): ByteArray = rawPayload.copyOf()

    fun clearPayload() {
        rawPayload.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdbPairingPacket) return false
        return header == other.header && rawPayload.contentEquals(other.rawPayload)
    }

    override fun hashCode(): Int = 31 * header.hashCode() + rawPayload.contentHashCode()

    override fun toString(): String =
        "AdbPairingPacket(version=${header.version}, type=${header.type}, payloadSize=${rawPayload.size})"

    companion object {
        fun spake2Msg(payload: ByteArray): AdbPairingPacket = AdbPairingPacket(
            header = PairingPacketHeader(
                version = AdbPairingPacketCodec.PROTOCOL_VERSION,
                type = AdbPairingPacketType.SPAKE2_MSG,
                payloadSize = payload.size,
            ),
            payload = payload,
        )

        fun peerInfo(encryptedPayload: ByteArray): AdbPairingPacket = AdbPairingPacket(
            header = PairingPacketHeader(
                version = AdbPairingPacketCodec.PROTOCOL_VERSION,
                type = AdbPairingPacketType.PEER_INFO,
                payloadSize = encryptedPayload.size,
            ),
            payload = encryptedPayload,
        )
    }
}

/**
 * AOSP `libadb` `PeerInfo::Type` identifiers.
 */
enum class PeerInfoType(val wireId: Byte) {
    ADB_RSA_PUB_KEY(0),
    ADB_DEVICE_GUID(1),
    ;

    companion object {
        fun fromWireId(id: Byte): PeerInfoType? =
            entries.firstOrNull { it.wireId == id }
    }
}

/**
 * AOSP `libadb` `PeerInfo` record encoded into a fixed 8192-byte zero-padded frame:
 * `[type: u8][data: 8191 bytes zero-padded]`.
 *
 * Security invariant: [toString] never prints key bytes or full payload contents.
 */
class PeerInfo(
    val type: PeerInfoType,
    data: ByteArray,
) {
    private val paddedData: ByteArray = ByteArray(DATA_SIZE)

    init {
        if (data.size > DATA_SIZE) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_INVALID_PEER_INFO,
                detail = "PeerInfo data exceeds $DATA_SIZE bytes (got ${data.size})",
            )
        }
        System.arraycopy(data, 0, paddedData, 0, data.size)
    }

    /**
     * Returns the exact fixed 8192-byte wire frame (`[type: u8][8191 zero-padded bytes]`).
     */
    fun encode(): ByteArray {
        val frame = ByteArray(FRAME_SIZE)
        frame[0] = type.wireId
        System.arraycopy(paddedData, 0, frame, 1, DATA_SIZE)
        return frame
    }

    /**
     * Returns a copy of the 8191-byte data region.
     */
    fun copyPaddedData(): ByteArray = paddedData.copyOf()

    /**
     * Returns a copy of the data bytes up to the first NUL terminator (`0x00`).
     */
    fun copyNullTerminatedData(): ByteArray {
        val end = paddedData.indexOf(0.toByte()).let { if (it < 0) paddedData.size else it }
        return paddedData.copyOfRange(0, end)
    }

    /**
     * Decodes the NUL-terminated UTF-8 payload string (used for `ADB_DEVICE_GUID` and pubkey text).
     */
    fun dataAsUtf8(): String = String(copyNullTerminatedData(), StandardCharsets.UTF_8)

    fun clear() {
        paddedData.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerInfo) return false
        return type == other.type && paddedData.contentEquals(other.paddedData)
    }

    override fun hashCode(): Int = 31 * type.hashCode() + paddedData.contentHashCode()

    override fun toString(): String {
        val nonZeroLen = paddedData.indexOfLast { it != 0.toByte() } + 1
        return "PeerInfo(type=$type, payloadBytes=$nonZeroLen, frameSize=$FRAME_SIZE)"
    }

    companion object {
        const val FRAME_SIZE: Int = 8192
        const val DATA_SIZE: Int = FRAME_SIZE - 1

        fun rsaPublicKey(publicKeyBytes: ByteArray): PeerInfo =
            PeerInfo(PeerInfoType.ADB_RSA_PUB_KEY, publicKeyBytes)

        fun deviceGuid(guid: String): PeerInfo =
            PeerInfo(PeerInfoType.ADB_DEVICE_GUID, guid.toByteArray(StandardCharsets.UTF_8))

        @Throws(AdbPairingProtocolException::class)
        fun decode(frame: ByteArray): PeerInfo {
            if (frame.size != FRAME_SIZE) {
                throw AdbPairingProtocolException(
                    reasonCode = AdbPairingErrorCodes.ERR_INVALID_PEER_INFO,
                    detail = "PeerInfo frame must be exactly $FRAME_SIZE bytes (got ${frame.size})",
                )
            }
            val type = PeerInfoType.fromWireId(frame[0])
                ?: throw AdbPairingProtocolException(
                    reasonCode = AdbPairingErrorCodes.ERR_INVALID_PEER_INFO,
                    detail = "Unknown PeerInfo type: 0x${(frame[0].toInt() and 0xFF).toString(16)}",
                )
            return PeerInfo(type = type, data = frame.copyOfRange(1, FRAME_SIZE))
        }
    }
}

/**
 * Pure codec for AOSP `libadb` pairing packet headers and length-bounded packet I/O.
 */
object AdbPairingPacketCodec {
    const val PROTOCOL_VERSION: Int = 1
    const val HEADER_SIZE: Int = 6
    const val MAX_PAYLOAD_SIZE: Int = 16_384
    const val EXPORTED_KEY_LABEL: String = "adb-label\u0000"
    const val EXPORTED_KEY_SIZE: Int = 64

    fun encodeHeader(header: PairingPacketHeader): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(header.version.toByte())
        buf.put(header.type.wireId)
        buf.putInt(header.payloadSize)
        return buf.array()
    }

    @Throws(AdbPairingProtocolException::class)
    fun decodeHeader(bytes: ByteArray): PairingPacketHeader {
        if (bytes.size != HEADER_SIZE) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_INVALID_HEADER_SIZE,
                detail = "Pairing header must be exactly $HEADER_SIZE bytes (got ${bytes.size})",
            )
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get().toInt() and 0xFF
        val typeId = buf.get()
        val payloadSize = buf.int

        if (version != PROTOCOL_VERSION) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_UNSUPPORTED_VERSION,
                detail = "Unsupported pairing packet version: $version",
            )
        }
        val type = AdbPairingPacketType.fromWireId(typeId)
            ?: throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_UNKNOWN_PACKET_TYPE,
                detail = "Unknown pairing packet type: 0x${(typeId.toInt() and 0xFF).toString(16)}",
            )
        if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_SIZE) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE,
                detail = "Pairing payload size out of bounds: $payloadSize (max $MAX_PAYLOAD_SIZE)",
            )
        }
        return PairingPacketHeader(version = version, type = type, payloadSize = payloadSize)
    }

    @Throws(IOException::class)
    fun writePacket(output: OutputStream, packet: AdbPairingPacket) {
        val dataOut = output as? DataOutputStream ?: DataOutputStream(output)
        val headerBytes = encodeHeader(packet.header)
        val payload = packet.copyPayload()
        try {
            dataOut.write(headerBytes)
            if (payload.isNotEmpty()) {
                dataOut.write(payload)
            }
            dataOut.flush()
        } finally {
            payload.fill(0)
        }
    }

    @Throws(IOException::class)
    fun readPacket(input: InputStream): AdbPairingPacket {
        val dataIn = input as? DataInputStream ?: DataInputStream(input)
        val headerBytes = ByteArray(HEADER_SIZE)
        dataIn.readFully(headerBytes)
        // Validate version, type, and MAX_PAYLOAD_SIZE before allocating the payload buffer.
        val header = decodeHeader(headerBytes)
        val payload = ByteArray(header.payloadSize)
        if (header.payloadSize > 0) {
            try {
                dataIn.readFully(payload)
            } catch (eof: EOFException) {
                payload.fill(0)
                throw eof
            }
        }
        return try {
            AdbPairingPacket(header = header, payload = payload)
        } finally {
            payload.fill(0)
        }
    }
}

/**
 * Pluggable cryptographic SPAKE2 + AEAD session contract matching AOSP `pairing_auth`.
 *
 * Implementations MUST:
 * - Zero pairing codes, SPAKE2 ephemeral scalars, and derived AEAD keys on [close].
 * - Never log or persist key material or pairing codes.
 * - Return `false` / throw [AdbPairingProtocolException] on verification failure (fail closed).
 */
interface Spake2Session : Closeable {
    val isCipherReady: Boolean

    @Throws(AdbPairingProtocolException::class)
    fun generatePublicMessage(): ByteArray

    fun processPeerMessage(peerMessage: ByteArray): Boolean

    @Throws(AdbPairingProtocolException::class)
    fun encryptPeerInfo(plaintext: ByteArray): ByteArray

    @Throws(AdbPairingProtocolException::class)
    fun decryptPeerInfo(ciphertext: ByteArray): ByteArray
}

/**
 * Factory creating a fresh single-use [Spake2Session] bound to a transient 6-digit pairing code
 * and TLS exported keying material (`SSL_export_keying_material`, label `"adb-label\u0000"`, 64B).
 */
fun interface Spake2SessionFactory {
    @Throws(AdbPairingProtocolException::class)
    fun create(pairingCode: CharArray, tlsKeyingMaterial: ByteArray): Spake2Session
}

/**
 * Fail-closed default [Spake2SessionFactory] used when no native/crypto SPAKE2 engine is bound.
 * Never fake-passes or sends raw pairing codes on the wire.
 */
object UnboundSpake2SessionFactory : Spake2SessionFactory {
    override fun create(pairingCode: CharArray, tlsKeyingMaterial: ByteArray): Spake2Session {
        throw AdbPairingProtocolException(
            reasonCode = AdbPairingErrorCodes.ERR_SPAKE2_UNBOUND,
            detail = "SPAKE2 crypto backend is not bound",
        )
    }
}

/**
 * Pairing-port TLS transport exchanging AOSP [AdbPairingPacket] frames and exporting
 * TLS keying material for SPAKE2 password binding.
 */
interface AdbPairingTransport : Closeable {
    val isConnected: Boolean

    @Throws(IOException::class)
    fun exportKeyingMaterial(
        label: String = AdbPairingPacketCodec.EXPORTED_KEY_LABEL,
        context: ByteArray? = null,
        length: Int = AdbPairingPacketCodec.EXPORTED_KEY_SIZE,
    ): ByteArray

    @Throws(IOException::class)
    fun sendPacket(packet: AdbPairingPacket)

    @Throws(IOException::class)
    fun receivePacket(timeoutMs: Long): AdbPairingPacket
}

fun interface AdbPairingTransportFactory {
    @Throws(IOException::class)
    fun open(
        target: WirelessPairingTarget,
        timeoutMs: Long,
    ): AdbPairingTransport
}

/**
 * Production TLS pairing-port transport using strict TLS 1.3/1.2 and AOSP 6-byte packet framing.
 * Keying material export delegates to Android platform Conscrypt when present and fails closed
 * otherwise (never returns fabricated zeros).
 */
class TlsAdbPairingTransport private constructor(
    private val socket: SSLSocket,
    private val dataIn: DataInputStream,
    private val dataOut: DataOutputStream,
    private val keyingMaterialExporter: (SSLSocket, String, ByteArray?, Int) -> ByteArray,
) : AdbPairingTransport {
    private val disposed = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = !disposed.get() && socket.isConnected && !socket.isClosed

    override fun exportKeyingMaterial(label: String, context: ByteArray?, length: Int): ByteArray {
        if (disposed.get()) throw IOException("Pairing TLS transport is closed")
        if (length <= 0) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                detail = "Keying material length must be positive",
            )
        }
        val exported = try {
            keyingMaterialExporter(socket, label, context, length)
        } catch (err: AdbPairingProtocolException) {
            throw err
        } catch (err: Exception) {
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                detail = "TLS keying material export unavailable (${err.javaClass.simpleName})",
                cause = err,
            )
        }
        if (exported.size != length) {
            exported.fill(0)
            throw AdbPairingProtocolException(
                reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                detail = "TLS keying material length mismatch (expected $length, got ${exported.size})",
            )
        }
        return exported
    }

    override fun sendPacket(packet: AdbPairingPacket) {
        if (disposed.get()) throw IOException("Pairing TLS transport is closed")
        AdbPairingPacketCodec.writePacket(dataOut, packet)
    }

    override fun receivePacket(timeoutMs: Long): AdbPairingPacket {
        if (disposed.get()) throw IOException("Pairing TLS transport is closed")
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        socket.soTimeout = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return AdbPairingPacketCodec.readPacket(dataIn)
    }

    override fun close() {
        if (!disposed.compareAndSet(false, true)) return
        runCatching { dataIn.close() }
        runCatching { dataOut.close() }
        runCatching { socket.close() }
    }

    companion object {
        private val PREFERRED_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

        @Throws(IOException::class)
        fun connect(
            target: WirelessPairingTarget,
            timeoutMs: Long,
            sslSocketFactory: SSLSocketFactory = SSLContext.getDefault().socketFactory,
            allowLocalLan: Boolean = true,
            keyingMaterialExporter: (SSLSocket, String, ByteArray?, Int) -> ByteArray =
                ::exportWithConscryptIfAvailable,
        ): TlsAdbPairingTransport {
            if (!WirelessLoopbackPolicy.isTargetAllowed(target, allowLocalLan = allowLocalLan)) {
                throw IOException("Target host rejected by loopback/local policy")
            }
            val boundedTimeout = timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val rawSocket = Socket()
            try {
                rawSocket.connect(InetSocketAddress(target.host, target.port), boundedTimeout)
                rawSocket.soTimeout = boundedTimeout
                val sslSocket = sslSocketFactory.createSocket(
                    rawSocket,
                    target.host,
                    target.port,
                    true,
                ) as SSLSocket
                val supported = sslSocket.supportedProtocols.toSet()
                val enabled = PREFERRED_PROTOCOLS.filter { it in supported }.toTypedArray()
                if (enabled.isNotEmpty()) {
                    sslSocket.enabledProtocols = enabled
                }
                sslSocket.useClientMode = true
                sslSocket.startHandshake()
                return TlsAdbPairingTransport(
                    socket = sslSocket,
                    dataIn = DataInputStream(sslSocket.inputStream),
                    dataOut = DataOutputStream(sslSocket.outputStream),
                    keyingMaterialExporter = keyingMaterialExporter,
                )
            } catch (err: Exception) {
                runCatching { rawSocket.close() }
                if (err is IOException) throw err
                throw IOException(
                    WirelessErrorRedactor.redact(err.message) ?: "TLS_PAIRING_CONNECT_FAILED",
                )
            }
        }

        private fun exportWithConscryptIfAvailable(
            socket: SSLSocket,
            label: String,
            context: ByteArray?,
            length: Int,
        ): ByteArray {
            val conscryptClass = Class.forName("org.conscrypt.Conscrypt")
            val method = conscryptClass.getMethod(
                "exportKeyingMaterial",
                SSLSocket::class.java,
                String::class.java,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
            )
            val result = method.invoke(null, socket, label, context, length)
            return (result as? ByteArray)
                ?: throw AdbPairingProtocolException(
                    reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                    detail = "Conscrypt returned null keying material",
                )
        }
    }
}

/**
 * Outcome of executing the AOSP `libadb` pairing protocol exchange.
 */
sealed interface AdbPairingResult {
    data class Success(
        val peerInfo: PeerInfo,
        val peerGuid: String?,
    ) : AdbPairingResult

    data class Failure(
        val reasonCode: String,
        val retryable: Boolean,
        val detail: String? = null,
    ) : AdbPairingResult {
        override fun toString(): String {
            val safe = detail?.let { ", detail=${WirelessErrorRedactor.redact(it)}" }.orEmpty()
            return "Failure(reasonCode=$reasonCode, retryable=$retryable$safe)"
        }
    }
}

/**
 * Executes the strict AOSP `libadb` pairing handshake over an [AdbPairingTransport]:
 * 1. Export TLS keying material (`"adb-label\u0000"`, 64B).
 * 2. Initialize [Spake2Session] with transient 6-digit pairing code + keying material.
 * 3. Exchange `SPAKE2_MSG` packets (`version = 1, type = 0`).
 * 4. Derive AEAD cipher from peer's `SPAKE2_MSG` (fail closed if invalid).
 * 5. Exchange encrypted 8192-byte fixed padded `PEER_INFO` packets (`version = 1, type = 1`).
 * 6. Validate decrypted peer `PeerInfo` (exact 8192B, known type, non-empty GUID when `ADB_DEVICE_GUID`).
 * 7. Zero all transient key/plaintext/code buffers before returning.
 */
class AdbPairingProtocolRunner(
    private val spake2SessionFactory: Spake2SessionFactory = UnboundSpake2SessionFactory,
) {
    fun execute(
        transport: AdbPairingTransport,
        pairingCode: CharArray,
        localPeerInfo: PeerInfo,
        timeoutMs: Long,
    ): AdbPairingResult {
        if (!WirelessPairingCodeValidator.isValid(pairingCode)) {
            return redactedFailure(
                reasonCode = WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                retryable = true,
                rawDetail = "Pairing code must be exactly 6 ASCII digits",
                transientSecrets = listOf(pairingCode),
            )
        }

        val keyingMaterial = try {
            transport.exportKeyingMaterial(
                label = AdbPairingPacketCodec.EXPORTED_KEY_LABEL,
                context = null,
                length = AdbPairingPacketCodec.EXPORTED_KEY_SIZE,
            )
        } catch (err: AdbPairingProtocolException) {
            return redactedFailure(err.reasonCode, retryable = false, rawDetail = err.message, listOf(pairingCode))
        } catch (err: Exception) {
            return redactedFailure(
                reasonCode = AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL,
                retryable = true,
                rawDetail = err.message,
                transientSecrets = listOf(pairingCode),
            )
        }

        val codeCopy = pairingCode.copyOf()
        var session: Spake2Session? = null
        try {
            session = try {
                spake2SessionFactory.create(codeCopy, keyingMaterial)
            } catch (err: AdbPairingProtocolException) {
                return redactedFailure(
                    reasonCode = err.reasonCode,
                    retryable = err.reasonCode != AdbPairingErrorCodes.ERR_SPAKE2_UNBOUND,
                    rawDetail = err.message,
                    transientSecrets = listOf(pairingCode),
                )
            }

            // Step 1: Send client SPAKE2_MSG packet.
            val clientSpake2Msg = try {
                session.generatePublicMessage()
            } catch (err: AdbPairingProtocolException) {
                return redactedFailure(err.reasonCode, retryable = false, rawDetail = err.message, listOf(pairingCode))
            }
            if (clientSpake2Msg.isEmpty() || clientSpake2Msg.size > AdbPairingPacketCodec.MAX_PAYLOAD_SIZE) {
                clientSpake2Msg.fill(0)
                return redactedFailure(
                    reasonCode = AdbPairingErrorCodes.ERR_SPAKE2_HANDSHAKE_FAILED,
                    retryable = false,
                    rawDetail = "Client SPAKE2 message size out of bounds",
                    transientSecrets = listOf(pairingCode),
                )
            }
            val outboundSpake2 = AdbPairingPacket.spake2Msg(clientSpake2Msg)
            clientSpake2Msg.fill(0)
            try {
                transport.sendPacket(outboundSpake2)
            } finally {
                outboundSpake2.clearPayload()
            }

            // Step 2: Receive and validate peer SPAKE2_MSG packet.
            val peerSpake2Packet = transport.receivePacket(timeoutMs)
            try {
                if (peerSpake2Packet.header.type != AdbPairingPacketType.SPAKE2_MSG) {
                    return redactedFailure(
                        reasonCode = AdbPairingErrorCodes.ERR_UNEXPECTED_PACKET_TYPE,
                        retryable = false,
                        rawDetail = "Expected SPAKE2_MSG but received ${peerSpake2Packet.header.type}",
                        transientSecrets = listOf(pairingCode),
                    )
                }
                val peerSpake2Bytes = peerSpake2Packet.copyPayload()
                val ok = try {
                    session.processPeerMessage(peerSpake2Bytes)
                } finally {
                    peerSpake2Bytes.fill(0)
                }
                if (!ok || !session.isCipherReady) {
                    return redactedFailure(
                        reasonCode = AdbPairingErrorCodes.ERR_SPAKE2_HANDSHAKE_FAILED,
                        retryable = true,
                        rawDetail = "SPAKE2 peer message rejected or cipher not ready",
                        transientSecrets = listOf(pairingCode),
                    )
                }
            } finally {
                peerSpake2Packet.clearPayload()
            }

            // Step 3: Encrypt and send fixed 8192-byte local PEER_INFO frame.
            val localPlain = localPeerInfo.encode()
            val localEncrypted = try {
                session.encryptPeerInfo(localPlain)
            } catch (err: AdbPairingProtocolException) {
                return redactedFailure(err.reasonCode, retryable = false, rawDetail = err.message, listOf(pairingCode))
            } catch (err: Exception) {
                return redactedFailure(
                    reasonCode = AdbPairingErrorCodes.ERR_PEER_INFO_ENCRYPT_FAILED,
                    retryable = false,
                    rawDetail = err.message,
                    transientSecrets = listOf(pairingCode),
                )
            } finally {
                localPlain.fill(0)
            }
            if (localEncrypted.isEmpty() || localEncrypted.size > AdbPairingPacketCodec.MAX_PAYLOAD_SIZE) {
                localEncrypted.fill(0)
                return redactedFailure(
                    reasonCode = AdbPairingErrorCodes.ERR_PAYLOAD_TOO_LARGE,
                    retryable = false,
                    rawDetail = "Encrypted PeerInfo size out of bounds",
                    transientSecrets = listOf(pairingCode),
                )
            }
            val outboundPeerInfo = AdbPairingPacket.peerInfo(localEncrypted)
            localEncrypted.fill(0)
            try {
                transport.sendPacket(outboundPeerInfo)
            } finally {
                outboundPeerInfo.clearPayload()
            }

            // Step 4: Receive, decrypt, and validate peer PEER_INFO packet.
            val peerInfoPacket = transport.receivePacket(timeoutMs)
            val peerInfo: PeerInfo = try {
                if (peerInfoPacket.header.type != AdbPairingPacketType.PEER_INFO) {
                    return redactedFailure(
                        reasonCode = AdbPairingErrorCodes.ERR_UNEXPECTED_PACKET_TYPE,
                        retryable = false,
                        rawDetail = "Expected PEER_INFO but received ${peerInfoPacket.header.type}",
                        transientSecrets = listOf(pairingCode),
                    )
                }
                val peerEncrypted = peerInfoPacket.copyPayload()
                val peerDecrypted = try {
                    session.decryptPeerInfo(peerEncrypted)
                } catch (err: AdbPairingProtocolException) {
                    return redactedFailure(
                        reasonCode = err.reasonCode,
                        retryable = true,
                        rawDetail = err.message,
                        transientSecrets = listOf(pairingCode),
                    )
                } catch (err: Exception) {
                    return redactedFailure(
                        reasonCode = AdbPairingErrorCodes.ERR_PEER_INFO_DECRYPT_FAILED,
                        retryable = true,
                        rawDetail = err.message,
                        transientSecrets = listOf(pairingCode),
                    )
                } finally {
                    peerEncrypted.fill(0)
                }
                try {
                    PeerInfo.decode(peerDecrypted)
                } finally {
                    peerDecrypted.fill(0)
                }
            } finally {
                peerInfoPacket.clearPayload()
            }

            val peerGuid = if (peerInfo.type == PeerInfoType.ADB_DEVICE_GUID) {
                val guid = peerInfo.dataAsUtf8().trim()
                if (guid.isEmpty()) {
                    peerInfo.clear()
                    return redactedFailure(
                        reasonCode = AdbPairingErrorCodes.ERR_EMPTY_PEER_GUID,
                        retryable = false,
                        rawDetail = "Peer ADB_DEVICE_GUID is empty",
                        transientSecrets = listOf(pairingCode),
                    )
                }
                guid
            } else {
                null
            }

            return AdbPairingResult.Success(
                peerInfo = peerInfo,
                peerGuid = peerGuid,
            )
        } catch (err: AdbPairingProtocolException) {
            return redactedFailure(err.reasonCode, retryable = false, rawDetail = err.message, listOf(pairingCode))
        } catch (err: Exception) {
            return redactedFailure(
                reasonCode = AdbPairingErrorCodes.ERR_PROTOCOL_VIOLATION,
                retryable = true,
                rawDetail = err.message,
                transientSecrets = listOf(pairingCode),
            )
        } finally {
            codeCopy.fill('\u0000')
            keyingMaterial.fill(0)
            runCatching { session?.close() }
        }
    }

    private fun redactedFailure(
        reasonCode: String,
        retryable: Boolean,
        rawDetail: String?,
        transientSecrets: Collection<CharArray>,
    ): AdbPairingResult.Failure = AdbPairingResult.Failure(
        reasonCode = reasonCode,
        retryable = retryable,
        detail = WirelessErrorRedactor.redact(rawDetail, transientSecrets),
    )
}
