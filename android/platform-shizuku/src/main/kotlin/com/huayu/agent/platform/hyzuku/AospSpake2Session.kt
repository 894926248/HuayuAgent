package com.huayu.agent.platform.hyzuku

import java.math.BigInteger
import java.math.BigInteger.ONE
import java.math.BigInteger.ZERO
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class AospSpake2Role { CLIENT, SERVER }

object AospSpake2SessionFactory : Spake2SessionFactory {
    override fun create(pairingCode: CharArray, tlsKeyingMaterial: ByteArray): Spake2Session =
        AospSpake2Session(pairingCode, tlsKeyingMaterial)
}

/** BoringSSL spake25519 + ADB pairing_auth. BigInteger is variable-time and not erasable;
 * only mutable buffers owned by this session can be explicitly wiped on the JVM. */
class AospSpake2Session(
    pairingCode: CharArray,
    tlsKeyingMaterial: ByteArray,
    private val role: AospSpake2Role = AospSpake2Role.CLIENT,
    private val random: SecureRandom = SecureRandom(),
) : Spake2Session {
    private val passwordHash: ByteArray
    private val exponent = ByteArray(32)
    private var outbound: ByteArray? = null
    private var key: ByteArray? = null
    private var closed = false
    private var sent = 0L
    private var received = 0L

    init {
        if (!WirelessPairingCodeValidator.isValid(pairingCode)) invalidHandshake()
        if (tlsKeyingMaterial.size != AdbPairingPacketCodec.EXPORTED_KEY_SIZE) {
            throw AdbPairingProtocolException(AdbPairingErrorCodes.ERR_MISSING_KEYING_MATERIAL)
        }
        val digest = MessageDigest.getInstance("SHA-512")
        pairingCode.forEach { digest.update(it.code.toByte()) }
        passwordHash = digest.digest(tlsKeyingMaterial)
    }

    override val isCipherReady: Boolean @Synchronized get() = key != null

    @Synchronized
    override fun generatePublicMessage(): ByteArray {
        if (closed || outbound != null || key != null) invalidHandshake()
        val entropy = ByteArray(64)
        try {
            random.nextBytes(entropy)
            val x = littleInteger(entropy).mod(ORDER).shiftLeft(3)
            if (x == ZERO) invalidHandshake()
            x.writeLittle(exponent)
            val mask = if (role == AospSpake2Role.CLIENT) M else N
            val message = (BASE.times(x) + mask.times(maskScalar())).encode()
            outbound = message
            return message.copyOf()
        } finally {
            entropy.fill(0)
            if (outbound == null) close()
        }
    }

    // BoringSSL adds multiples of L to clear the low three bits without changing w mod L.
    private fun maskScalar(): BigInteger {
        var w = littleInteger(passwordHash).mod(ORDER)
        repeat(3) { bit -> if (w.testBit(bit)) w += ORDER.shiftLeft(bit) }
        return w
    }

    @Synchronized
    override fun processPeerMessage(peerMessage: ByteArray): Boolean {
        val own = outbound ?: invalidHandshake()
        try {
            if (peerMessage.size != 32 || peerMessage.contentEquals(own)) invalidHandshake()
            val peer = peerMessage.copyOf()
            val point = Edwards.decode(peer)
            if (point.identity || !point.times(ORDER).identity) invalidHandshake()
            val client = role == AospSpake2Role.CLIENT
            val mask = if (client) N else M
            val unmasked = point + mask.times(maskScalar()).negated()
            if (unmasked.identity) invalidHandshake()
            val shared = unmasked.times(littleInteger(exponent)).encode()
            try {
                key = if (client) derive(own, peer, shared) else derive(peer, own, shared)
            } finally {
                shared.fill(0)
            }
            return true
        } finally {
            eraseHandshake()
            if (key == null) close()
        }
    }

    private fun derive(alice: ByteArray, bob: ByteArray, shared: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-512")
        // pairing_auth.cpp uses sizeof(name), including the C terminator, but sizeof(info)-1.
        for (field in arrayOf(CLIENT_NAME, SERVER_NAME, alice, bob, shared, passwordHash)) {
            digest.update(ByteBuffer.allocate(8).order(LITTLE_ENDIAN).putLong(field.size.toLong()).array())
            digest.update(field)
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(mac.macLength), mac.algorithm))
        val transcript = digest.digest()
        val prk = try { mac.doFinal(transcript) } finally { transcript.fill(0) }
        try {
            mac.init(SecretKeySpec(prk, mac.algorithm))
            mac.update(INFO)
            mac.update(1.toByte())
            val block = mac.doFinal()
            return try { block.copyOf(16) } finally { block.fill(0) }
        } finally {
            prk.fill(0)
        }
    }

    @Synchronized
    override fun encryptPeerInfo(plaintext: ByteArray): ByteArray =
        crypt(Cipher.ENCRYPT_MODE, plaintext, sent).also { sent++ }

    @Synchronized
    override fun decryptPeerInfo(ciphertext: ByteArray): ByteArray =
        crypt(Cipher.DECRYPT_MODE, ciphertext, received).also { received++ }

    private fun crypt(mode: Int, input: ByteArray, sequence: Long): ByteArray {
        val encrypt = mode == Cipher.ENCRYPT_MODE
        val error = if (encrypt) AdbPairingErrorCodes.ERR_PEER_INFO_ENCRYPT_FAILED
            else AdbPairingErrorCodes.ERR_PEER_INFO_DECRYPT_FAILED
        val aes = key ?: throw AdbPairingProtocolException(error)
        if (sequence == Long.MAX_VALUE || input.size != PeerInfo.FRAME_SIZE + (if (encrypt) 0 else TAG_BYTES)) {
            close()
            throw AdbPairingProtocolException(error)
        }
        // AOSP maintains independent transmit and receive sequence spaces inside TLS.
        val nonce = ByteBuffer.allocate(12).order(LITTLE_ENDIAN).putLong(sequence).array()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, SecretKeySpec(aes, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            return cipher.doFinal(input)
        } catch (_: GeneralSecurityException) {
            close()
            throw AdbPairingProtocolException(error)
        }
    }

    private fun eraseHandshake() {
        passwordHash.fill(0)
        exponent.fill(0)
        outbound?.fill(0)
        outbound = null
    }

    @Synchronized
    override fun close() {
        closed = true
        eraseHandshake()
        key?.fill(0)
        key = null
    }

    private companion object {
        const val TAG_BYTES = 16
        val CLIENT_NAME = "adb pair client\u0000".toByteArray()
        val SERVER_NAME = "adb pair server\u0000".toByteArray()
        val INFO = "adb pairing_auth aes-128-gcm key".toByteArray()
        val ORDER = BigInteger("1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16)
        val BASE = Edwards.compressed("58" + "66".repeat(31))
        // BoringSSL crypto/curve25519/spake25519.cc, compressed M and N.
        val M = Edwards.compressed("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
        val N = Edwards.compressed("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")
    }
}

private fun invalidHandshake(): Nothing =
    throw AdbPairingProtocolException(AdbPairingErrorCodes.ERR_SPAKE2_HANDSHAKE_FAILED)

private fun littleInteger(bytes: ByteArray): BigInteger {
    val big = bytes.reversedArray()
    return try { BigInteger(1, big) } finally { big.fill(0) }
}

private fun BigInteger.writeLittle(destination: ByteArray) {
    val raw = toByteArray()
    try {
        for (i in raw.indices) destination[i] = raw[raw.lastIndex - i]
    } finally {
        raw.fill(0)
    }
}

/** Extended twisted Edwards coordinates (RFC 8032 section 5.1.4). */
private class Edwards(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
    val identity get() = x == ZERO && y == z
    fun negated() = Edwards((-x).mod(P), y, z, (-t).mod(P))

    operator fun plus(other: Edwards): Edwards {
        val a = ((y - x) * (other.y - other.x)).mod(P)
        val b = ((y + x) * (other.y + other.x)).mod(P)
        val c = (t * other.t * TWO_D).mod(P)
        val d = (z * other.z).shiftLeft(1).mod(P)
        val e = b - a
        val f = d - c
        val g = d + c
        val h = b + a
        return Edwards((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    fun times(scalar: BigInteger): Edwards {
        var result = IDENTITY
        for (bit in 255 downTo 0) {
            val doubled = result + result
            val added = doubled + this
            result = if (scalar.testBit(bit)) added else doubled
        }
        return result
    }

    fun encode(): ByteArray {
        val inverse = z.modInverse(P)
        val bytes = ByteArray(32)
        (y * inverse).mod(P).writeLittle(bytes)
        if ((x * inverse).mod(P).testBit(0)) bytes[31] = (bytes[31].toInt() or 128).toByte()
        return bytes
    }

    companion object {
        private val P = ONE.shiftLeft(255) - BigInteger.valueOf(19)
        private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val TWO_D = D.shiftLeft(1).mod(P)
        private val SQRT_MINUS_ONE = BigInteger.valueOf(2).modPow((P - ONE).shiftRight(2), P)
        private val IDENTITY = Edwards(ZERO, ONE, ONE, ZERO)

        fun compressed(hex: String) = decode(ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })

        fun decode(bytes: ByteArray): Edwards {
            val packed = littleInteger(bytes)
            val odd = packed.testBit(255)
            val y = packed.clearBit(255)
            if (y >= P) invalidHandshake()
            val yy = (y * y).mod(P)
            val xx = ((yy - ONE) * (D * yy + ONE).modInverse(P)).mod(P)
            var x = xx.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
            if ((x * x).mod(P) != xx) x = (x * SQRT_MINUS_ONE).mod(P)
            if ((x * x).mod(P) != xx || (x == ZERO && odd)) invalidHandshake()
            if (x.testBit(0) != odd) x = P - x
            return Edwards(x, y, ONE, (x * y).mod(P))
        }
    }
}
