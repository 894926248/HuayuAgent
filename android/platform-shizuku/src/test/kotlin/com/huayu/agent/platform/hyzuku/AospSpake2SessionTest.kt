package com.huayu.agent.platform.hyzuku

import java.security.MessageDigest
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AospSpake2SessionTest {
    private val tls = ByteArray(64) { it.toByte() }
    private val code = "482913"

    private fun pair(
        clientCode: String = code,
        serverCode: String = code,
        serverTls: ByteArray = tls,
    ): Pair<AospSpake2Session, AospSpake2Session> {
        val client = AospSpake2Session(clientCode.toCharArray(), tls.copyOf(), AospSpake2Role.CLIENT)
        val server = AospSpake2Session(serverCode.toCharArray(), serverTls.copyOf(), AospSpake2Role.SERVER)
        val c = client.generatePublicMessage()
        val s = server.generatePublicMessage()
        assertTrue(client.processPeerMessage(s))
        assertTrue(server.processPeerMessage(c))
        return client to server
    }

    @Test fun clientServerRoundTrip_encryptsAndDecryptsPeerInfo() {
        val (client, server) = pair()
        val frame = ByteArray(PeerInfo.FRAME_SIZE) { (it * 13).toByte() }
        val encrypted = client.encryptPeerInfo(frame)
        assertTrue(encrypted.size == frame.size + 16)
        assertArrayEquals(frame, server.decryptPeerInfo(encrypted))
        val response = ByteArray(PeerInfo.FRAME_SIZE) { 2 }
        assertArrayEquals(response, client.decryptPeerInfo(server.encryptPeerInfo(response)))
        client.close(); server.close()
    }

    @Test fun wrongPairingCode_failsAuthentication() {
        val (client, server) = pair(serverCode = "482914")
        val encrypted = client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE))
        assertFails { server.decryptPeerInfo(encrypted) }
        client.close(); server.close()
    }

    @Test fun differentTlsMaterial_failsAuthentication() {
        val (client, server) = pair(serverTls = ByteArray(64) { (it + 1).toByte() })
        assertFails { server.decryptPeerInfo(client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE))) }
        client.close(); server.close()
    }

    @Test fun tamperedCiphertext_failsClosed() {
        val (client, server) = pair()
        val encrypted = client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE) { 7 })
        encrypted[0] = (encrypted[0].toInt() xor 1).toByte()
        assertFails { server.decryptPeerInfo(encrypted) }
        // Authentication failure closes the session, preventing nonce reuse or resynchronization.
        assertFalse(server.isCipherReady)
        client.close(); server.close()
    }

    @Test fun wrongSequenceAndReplayFailClosed() {
        for (replay in listOf(true, false)) {
            val (client, server) = pair()
            val frame = ByteArray(PeerInfo.FRAME_SIZE)
            val first = client.encryptPeerInfo(frame)
            val second = client.encryptPeerInfo(frame)
            if (replay) assertArrayEquals(frame, server.decryptPeerInfo(first))
            assertFails { server.decryptPeerInfo(if (replay) first else second) }
            assertFalse(server.isCipherReady)
            client.close()
        }
    }

    @Test fun invalidPointsAndTruncatedTagFailClosed() {
        for (invalid in listOf(ByteArray(31), ByteArray(32), ByteArray(32).apply { this[0] = 1 }, ByteArray(32) { -1 })) {
            val client = AospSpake2SessionFactory.create(code.toCharArray(), tls)
            client.generatePublicMessage()
            assertFails { client.processPeerMessage(invalid) }
            assertFalse(client.isCipherReady)
        }
        val (client, server) = pair()
        val packet = client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE))
        assertFails { server.decryptPeerInfo(packet.copyOf(packet.size - 1)) }
        assertFalse(server.isCipherReady)
        client.close()
    }

    @Test fun matchesIndependentAffineEdwardsAndAesGcmVector() {
        // Independent affine arithmetic + Python cryptography AESGCM; entropy bytes start at 1 and 2.
        fun session(role: AospSpake2Role, start: Int) = AospSpake2Session(
            code.toCharArray(), tls, role, object : SecureRandom() {
                override fun nextBytes(bytes: ByteArray) {
                    for (i in bytes.indices) bytes[i] = (start + i).toByte()
                }
            },
        )
        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
        val client = session(AospSpake2Role.CLIENT, 1)
        val server = session(AospSpake2Role.SERVER, 2)
        val c = client.generatePublicMessage()
        val s = server.generatePublicMessage()
        assertEquals("246e01eb83127e5e6d5a93e46c7831e3559bff08fac05013cc337a61e7cdfa10", c.hex())
        assertEquals("707005c711711a14bb972e237f2228649b8c946db0c4e397b8164f4b92ec855b", s.hex())
        client.processPeerMessage(s)
        server.processPeerMessage(c)
        for (hash in listOf(
            "cc0a74fef9f4637b452e080dbdaf53aea6cc9ca3bbb0ea940ab6aba89ee8ed5e",
            "e216b03630aa94f6140eb3a6af0d4db43bd9f72dd96cffb9d82334da9cc21bfb",
        )) {
            val packet = client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE))
            assertEquals(hash, MessageDigest.getInstance("SHA-256").digest(packet).hex())
            assertArrayEquals(ByteArray(PeerInfo.FRAME_SIZE), server.decryptPeerInfo(packet))
        }
        client.close()
        server.close()
    }

    @Test fun postClose_operations_failClosed_withoutSecretLeakage() {
        val (client, server) = pair()
        server.close()
        val buffers = client.javaClass.declaredFields.filter { it.type == ByteArray::class.java &&
            !java.lang.reflect.Modifier.isStatic(it.modifiers) }.mapNotNull {
            it.isAccessible = true
            it.get(client) as ByteArray?
        }
        assertTrue(buffers.any { bytes -> bytes.any { it != 0.toByte() } })
        client.close()
        assertTrue(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
        assertFails { client.decryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE + 16)) }
        assertFails { client.generatePublicMessage() }
        assertFails { client.processPeerMessage(ByteArray(32)) }
        assertFails { client.encryptPeerInfo(ByteArray(PeerInfo.FRAME_SIZE)) }
        assertFalse(client.toString().contains(code))
        assertFalse(client.toString().contains(tls.joinToString()))
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
        } catch (failure: AdbPairingProtocolException) {
            assertFalse(failure.toString().contains(code))
            assertFalse(failure.toString().contains(tls.joinToString()))
            return
        }
        throw AssertionError("operation unexpectedly succeeded")
    }
}
