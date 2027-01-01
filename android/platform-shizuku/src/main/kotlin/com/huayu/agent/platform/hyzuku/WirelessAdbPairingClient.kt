package com.huayu.agent.platform.hyzuku

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.huayu.agent.bridge.contracts.CredentialRef
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Target endpoint for Android Wireless Debugging (`uid=2000` shell TLS pairing).
 */
data class WirelessPairingTarget(
    val host: String,
    val port: Int,
    val serviceName: String? = null,
    val serviceType: String? = null,
) {
    init {
        require(host.isNotBlank()) { "Pairing host must not be blank" }
        require(port in 1..65535) { "Pairing port must be in 1..65535" }
    }
}

/**
 * Strict validator for 6-digit ASCII Android Wireless Debugging pairing codes.
 */
object WirelessPairingCodeValidator {
    const val REQUIRED_LENGTH: Int = 6

    fun isValid(code: CharArray): Boolean {
        if (code.size != REQUIRED_LENGTH) return false
        return code.all { it in '0'..'9' }
    }

    fun validate(code: CharArray): Boolean = isValid(code)
}

/**
 * Redacts transient secrets, pairing codes, tokens, and private key blocks from error strings.
 */
object WirelessErrorRedactor {
    private const val REDACTED_PLACEHOLDER = "[REDACTED]"
    private const val MAX_MESSAGE_LENGTH = 256

    private val PEM_BLOCK_REGEX = Regex(
        pattern = """-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----""",
        options = setOf(RegexOption.IGNORE_CASE),
    )
    private val LABELED_SECRET_REGEX = Regex(
        pattern = """(?i)\b(pairing[_-]?code|passcode|code|token|secret|password|private[_-]?key|api[_-]?key|authorization)\s*([=:])\s*(?:bearer\s+)?([^\s,;]+)""",
    )
    private val BEARER_REGEX = Regex(
        pattern = """(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*""",
    )
    private val STANDALONE_SIX_DIGIT_REGEX = Regex("""\b\d{6}\b""")

    fun redact(
        rawMessage: String?,
        transientSecrets: Collection<CharArray> = emptyList(),
    ): String? {
        if (rawMessage.isNullOrBlank()) return null
        var sanitized: String = rawMessage
        for (secret in transientSecrets) {
            if (secret.isNotEmpty() && secret.any { it != '\u0000' }) {
                val needle = String(secret)
                sanitized = sanitized.replace(needle, REDACTED_PLACEHOLDER)
            }
        }
        sanitized = PEM_BLOCK_REGEX.replace(sanitized, REDACTED_PLACEHOLDER)
        sanitized = LABELED_SECRET_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED_PLACEHOLDER"
        }
        sanitized = BEARER_REGEX.replace(sanitized, "Bearer $REDACTED_PLACEHOLDER")
        sanitized = STANDALONE_SIX_DIGIT_REGEX.replace(sanitized, REDACTED_PLACEHOLDER)
        sanitized = sanitized.replace(Regex("""[\r\n\t]+"""), " ").trim()
        return if (sanitized.length <= MAX_MESSAGE_LENGTH) {
            sanitized
        } else {
            sanitized.take(MAX_MESSAGE_LENGTH) + "..."
        }
    }
}

/**
 * Policy validating loopback or local-network targets for Wireless Debugging sockets.
 */
object WirelessLoopbackPolicy {
    fun isLoopbackHost(host: String): Boolean {
        val normalized = normalizeHost(host)
        if (normalized == "localhost" || normalized == "::1" || normalized == "0:0:0:0:0:0:0:1") {
            return true
        }
        val ipv4 = parseIpv4(normalized) ?: return false
        return ipv4[0] == 127
    }

    fun isLocalHost(host: String): Boolean {
        if (isLoopbackHost(host)) return true
        val normalized = normalizeHost(host)
        if (normalized.startsWith("fe80:") || normalized.startsWith("fc") || normalized.startsWith("fd")) {
            return normalized.contains(':')
        }
        val ipv4 = parseIpv4(normalized) ?: return false
        return ipv4[0] == 10 ||
            (ipv4[0] == 172 && ipv4[1] in 16..31) ||
            (ipv4[0] == 192 && ipv4[1] == 168) ||
            (ipv4[0] == 169 && ipv4[1] == 254)
    }

    fun isTargetAllowed(target: WirelessPairingTarget, allowLocalLan: Boolean = true): Boolean =
        if (allowLocalLan) isLocalHost(target.host) else isLoopbackHost(target.host)

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").lowercase()

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val value = parts[i].toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }
}

/**
 * Pairing session parameters referencing the client TLS identity strictly via [CredentialRef].
 * Plaintext pairing codes are transient and must never be persisted or logged.
 */
data class WirelessPairingRequest(
    val target: WirelessPairingTarget,
    val pairingCode: CharArray,
    val keyRef: CredentialRef,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    init {
        require(pairingCode.isNotEmpty()) { "Pairing code must not be empty" }
        require(timeoutMs > 0L) { "Pairing timeoutMs must be positive" }
    }

    fun clearPairingCode() {
        pairingCode.fill('\u0000')
    }

    fun hasValidCodeFormat(): Boolean = WirelessPairingCodeValidator.isValid(pairingCode)

    override fun toString(): String =
        "WirelessPairingRequest(target=${target.host}:${target.port}, keyRef=$keyRef, timeoutMs=$timeoutMs)"

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
        const val SHELL_UID: Int = 2000
    }
}

/**
 * Exhaustive state machine for the built-in `Hyzuku` Wireless Debugging TLS pairing flow.
 *
 * Canonical lifecycle: `Idle -> Discovering -> Pairing -> Verifying -> Paired | Failed`.
 */
sealed interface WirelessPairingState {
    data object Idle : WirelessPairingState
    data object Discovering : WirelessPairingState
    data class Pairing(val target: WirelessPairingTarget) : WirelessPairingState
    data class Verifying(val target: WirelessPairingTarget) : WirelessPairingState
    data class Paired(
        val keyRef: CredentialRef,
        val shellUid: Int = WirelessPairingRequest.SHELL_UID,
        val pairedAtMs: Long,
        val transportVersion: String? = null,
    ) : WirelessPairingState

    data class Failed(
        val reasonCode: String,
        val retryable: Boolean,
        val detail: String? = null,
    ) : WirelessPairingState {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }

        override fun toString(): String {
            val safeDetail = detail?.let { ", detail=${WirelessErrorRedactor.redact(it)}" }.orEmpty()
            return "Failed(reasonCode=$reasonCode, retryable=$retryable$safeDetail)"
        }

        companion object {
            fun redacted(
                reasonCode: String,
                retryable: Boolean,
                rawDetail: String?,
                transientSecrets: Collection<CharArray> = emptyList(),
            ): Failed = Failed(
                reasonCode = reasonCode,
                retryable = retryable,
                detail = WirelessErrorRedactor.redact(rawDetail, transientSecrets),
            )
        }
    }
}

/**
 * Result of executing a bounded command over an established `uid=2000` TLS shell session.
 */
data class WirelessShellOutcome(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
    val timedOut: Boolean,
    val durationMs: Long,
)

/**
 * Wire frame types for the `Hyzuku` loopback/TLS socket framing contract.
 */
enum class WirelessFrameType(val wireId: Byte) {
    @Deprecated("Replaced by AOSP AdbPairingProtocol SPAKE2_MSG and PEER_INFO packets")
    PAIR_HANDSHAKE(0x01),
    VERIFY_UID(0x02),
    SHELL_EXEC(0x03),
    SHELL_OUTPUT(0x04),
    ERROR(0x05),
    CLOSE(0x06),
    ;

    companion object {
        fun fromWireId(id: Byte): WirelessFrameType? = entries.firstOrNull { it.wireId == id }
    }
}

/**
 * Length-prefixed frame exchanged over a `Hyzuku` loopback/TLS socket:
 * `[4-byte big-endian payload length][1-byte frame type][payload bytes]`.
 */
data class WirelessFrame(
    val type: WirelessFrameType,
    val payload: ByteArray,
) {
    init {
        require(payload.size <= MAX_FRAME_PAYLOAD_BYTES) {
            "Frame payload exceeds max size ($MAX_FRAME_PAYLOAD_BYTES bytes)"
        }
    }

    fun payloadAsUtf8(): String = String(payload, StandardCharsets.UTF_8)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WirelessFrame) return false
        return type == other.type && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * type.hashCode() + payload.contentHashCode()

    companion object {
        const val HEADER_BYTES: Int = 5
        const val MAX_FRAME_PAYLOAD_BYTES: Int = 1 * 1024 * 1024

        fun utf8(type: WirelessFrameType, text: String): WirelessFrame =
            WirelessFrame(type = type, payload = text.toByteArray(StandardCharsets.UTF_8))
    }
}

/**
 * Pure stream-level framed socket helper enforcing strict frame size limits and clean close.
 */
class FramedWirelessSocket(
    private val input: InputStream,
    private val output: OutputStream,
    private val onClose: () -> Unit = {},
) : Closeable {
    private val dataIn = DataInputStream(input)
    private val dataOut = DataOutputStream(output)
    private val writeLock = Any()
    private val readLock = Any()
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    @Throws(IOException::class)
    fun writeFrame(frame: WirelessFrame) {
        if (closed.get()) throw IOException("FramedWirelessSocket is closed")
        synchronized(writeLock) {
            if (closed.get()) throw IOException("FramedWirelessSocket is closed")
            dataOut.writeInt(frame.payload.size)
            dataOut.writeByte(frame.type.wireId.toInt())
            if (frame.payload.isNotEmpty()) {
                dataOut.write(frame.payload)
            }
            dataOut.flush()
        }
    }

    @Throws(IOException::class)
    fun readFrame(): WirelessFrame {
        if (closed.get()) throw IOException("FramedWirelessSocket is closed")
        synchronized(readLock) {
            if (closed.get()) throw IOException("FramedWirelessSocket is closed")
            val length = dataIn.readInt()
            if (length < 0 || length > WirelessFrame.MAX_FRAME_PAYLOAD_BYTES) {
                throw IOException("Invalid frame payload length: $length")
            }
            val typeId = dataIn.readByte()
            val frameType = WirelessFrameType.fromWireId(typeId)
                ?: throw IOException("Unknown wireless frame type: 0x${(typeId.toInt() and 0xFF).toString(16)}")
            val payload = ByteArray(length)
            if (length > 0) {
                dataIn.readFully(payload)
            }
            return WirelessFrame(type = frameType, payload = payload)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { dataIn.close() }
        runCatching { dataOut.close() }
        runCatching { onClose() }
    }
}

/**
 * Framed loopback/TLS socket transport contract used by [DefaultWirelessAdbPairingClient].
 */
interface WirelessSocketTransport : Closeable {
    val isConnected: Boolean
    @Throws(IOException::class)
    fun sendFrame(frame: WirelessFrame)
    @Throws(IOException::class)
    fun receiveFrame(timeoutMs: Long): WirelessFrame
}

fun interface WirelessSocketTransportFactory {
    @Throws(IOException::class)
    fun open(
        target: WirelessPairingTarget,
        keyRef: CredentialRef,
        timeoutMs: Long,
    ): WirelessSocketTransport
}

/**
 * Production TLS socket transport enforcing TLS 1.3/1.2, strict timeouts, and idempotent disposal.
 */
class TlsSocketTransport private constructor(
    private val socket: SSLSocket,
    private val framed: FramedWirelessSocket,
) : WirelessSocketTransport {
    private val disposed = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = !disposed.get() && socket.isConnected && !socket.isClosed

    override fun sendFrame(frame: WirelessFrame) {
        if (disposed.get()) throw IOException("TLS transport is closed")
        framed.writeFrame(frame)
    }

    override fun receiveFrame(timeoutMs: Long): WirelessFrame {
        if (disposed.get()) throw IOException("TLS transport is closed")
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        socket.soTimeout = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return framed.readFrame()
    }

    override fun close() {
        if (!disposed.compareAndSet(false, true)) return
        runCatching { framed.close() }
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
        ): TlsSocketTransport {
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
                val framed = FramedWirelessSocket(
                    input = sslSocket.inputStream,
                    output = sslSocket.outputStream,
                    onClose = { runCatching { sslSocket.close() } },
                )
                return TlsSocketTransport(socket = sslSocket, framed = framed)
            } catch (err: Exception) {
                runCatching { rawSocket.close() }
                if (err is IOException) throw err
                throw IOException(
                    WirelessErrorRedactor.redact(err.message) ?: "TLS_CONNECT_FAILED",
                )
            }
        }
    }
}

/**
 * Cancellation handle returned when starting an NSD service discovery session.
 */
fun interface NsdDiscoveryHandle {
    fun stop()
}

/**
 * Pure-JVM abstraction over NSD service discovery so discovery + timeout cancellation
 * can be tested deterministically without an Android runtime.
 */
interface WirelessNsdBackend {
    fun startDiscovery(
        serviceType: String,
        onFound: (WirelessPairingTarget) -> Unit,
        onError: (Int) -> Unit,
    ): NsdDiscoveryHandle
}

/**
 * Helper coordinating Android Wireless Debugging NSD discovery
 * (`_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp`) with strict timeout cancellation.
 */
class WirelessAdbNsdDiscoveryHelper(
    private val backend: WirelessNsdBackend,
    private val allowLocalLan: Boolean = true,
) {
    suspend fun discoverPairingTarget(
        timeoutMs: Long = WirelessAdbPairingClient.DEFAULT_DISCOVERY_TIMEOUT_MS,
    ): WirelessPairingTarget? = discoverService(SERVICE_TYPE_PAIRING, timeoutMs)

    suspend fun discoverConnectTarget(
        timeoutMs: Long = WirelessAdbPairingClient.DEFAULT_DISCOVERY_TIMEOUT_MS,
    ): WirelessPairingTarget? = discoverService(SERVICE_TYPE_CONNECT, timeoutMs)

    suspend fun discoverService(
        serviceType: String,
        timeoutMs: Long,
    ): WirelessPairingTarget? {
        require(serviceType.isNotBlank()) { "serviceType must not be blank" }
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        val normalizedType = normalizeServiceType(serviceType)
        val handleRef = AtomicReference<NsdDiscoveryHandle?>(null)
        val stopRequested = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        fun stopOnce() {
            stopRequested.set(true)
            val current = handleRef.get() ?: return
            if (stopped.compareAndSet(false, true)) {
                runCatching { current.stop() }
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<WirelessPairingTarget?> { continuation ->
                    val completed = AtomicBoolean(false)
                    continuation.invokeOnCancellation { stopOnce() }
                    try {
                        val returnedHandle = backend.startDiscovery(
                            serviceType = normalizedType,
                            onFound = { target ->
                                if (
                                    WirelessLoopbackPolicy.isTargetAllowed(
                                        target,
                                        allowLocalLan = allowLocalLan,
                                    ) && completed.compareAndSet(false, true)
                                ) {
                                    stopOnce()
                                    if (continuation.isActive) {
                                        continuation.resume(target)
                                    }
                                }
                            },
                            onError = {
                                if (completed.compareAndSet(false, true)) {
                                    stopOnce()
                                    if (continuation.isActive) {
                                        continuation.resume(null)
                                    }
                                }
                            },
                        )
                        handleRef.set(returnedHandle)
                        if (stopRequested.get()) {
                            stopOnce()
                        }
                    } catch (_: Exception) {
                        if (completed.compareAndSet(false, true)) {
                            stopOnce()
                            if (continuation.isActive) {
                                continuation.resume(null)
                            }
                        }
                    }
                }
            }
        } finally {
            stopOnce()
        }
    }

    companion object {
        const val SERVICE_TYPE_PAIRING: String = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT: String = "_adb-tls-connect._tcp."

        fun normalizeServiceType(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.endsWith(".")) trimmed else "$trimmed."
        }
    }
}

/**
 * Android platform [WirelessNsdBackend] backed by official [NsdManager].
 */
class AndroidNsdManagerBackend(
    private val nsdManager: NsdManager,
) : WirelessNsdBackend {
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hyzuku-nsd").apply { isDaemon = true }
    }

    override fun startDiscovery(
        serviceType: String,
        onFound: (WirelessPairingTarget) -> Unit,
        onError: (Int) -> Unit,
    ): NsdDiscoveryHandle {
        val stopped = AtomicBoolean(false)
        val resolving = AtomicBoolean(false)
        var activeCallback: NsdManager.ServiceInfoCallback? = null

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (stopped.get()) return
                if (!resolving.compareAndSet(false, true)) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val infoCallback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            resolving.set(false)
                            onError(errorCode)
                        }

                        override fun onServiceUpdated(resolvedInfo: NsdServiceInfo) {
                            val host = resolvedInfo.hostAddresses.firstOrNull()?.hostAddress
                            val port = resolvedInfo.port
                            if (!host.isNullOrBlank() && port in 1..65535) {
                                onFound(
                                    WirelessPairingTarget(
                                        host = host,
                                        port = port,
                                        serviceName = resolvedInfo.serviceName,
                                        serviceType = resolvedInfo.serviceType,
                                    ),
                                )
                            } else {
                                resolving.set(false)
                            }
                        }

                        override fun onServiceLost() = Unit

                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                    activeCallback = infoCallback
                    runCatching {
                        nsdManager.registerServiceInfoCallback(serviceInfo, callbackExecutor, infoCallback)
                    }.onFailure {
                        resolving.set(false)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                resolving.set(false)
                            }

                            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = resolvedInfo.host?.hostAddress
                                val port = resolvedInfo.port
                                if (!host.isNullOrBlank() && port in 1..65535) {
                                    onFound(
                                        WirelessPairingTarget(
                                            host = host,
                                            port = port,
                                            serviceName = resolvedInfo.serviceName,
                                            serviceType = resolvedInfo.serviceType,
                                        ),
                                    )
                                } else {
                                    resolving.set(false)
                                }
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onError(errorCode)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)

        return NsdDiscoveryHandle {
            if (!stopped.compareAndSet(false, true)) return@NsdDiscoveryHandle
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activeCallback?.let { cb ->
                    runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
                }
            }
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
        }
    }
}

/**
 * TLS pairing and shell transport interface for `Hyzuku` Wireless Debugging mode.
 *
 * Implementations MUST wipe pairing codes after handshake completion, enforce bounded
 * timeouts/output caps, and avoid persisting plaintext credentials.
 */
interface WirelessAdbPairingClient {
    fun currentState(): WirelessPairingState
    suspend fun discoverTarget(timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS): WirelessPairingTarget?
    suspend fun discoverConnectTarget(timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS): WirelessPairingTarget? = null
    suspend fun pair(request: WirelessPairingRequest): WirelessPairingState
    suspend fun connect(keyRef: CredentialRef, host: String, port: Int): WirelessPairingState
    suspend fun executeShell(
        command: String,
        args: List<String>,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): WirelessShellOutcome
    fun cancelActive(commandId: String? = null)
    fun disconnect()

    /**
     * Releases all transport sockets and listeners idempotently.
     */
    fun dispose() {
        cancelActive(null)
        disconnect()
    }

    companion object {
        const val DEFAULT_DISCOVERY_TIMEOUT_MS: Long = 8_000L
        const val REASON_INVALID_PAIRING_CODE: String = "WIRELESS_INVALID_PAIRING_CODE"
        const val REASON_TARGET_REJECTED: String = "WIRELESS_TARGET_REJECTED"
        const val REASON_DISCOVERY_TIMEOUT: String = "WIRELESS_DISCOVERY_TIMEOUT"
        const val REASON_HANDSHAKE_FAILED: String = "WIRELESS_HANDSHAKE_FAILED"
        const val REASON_VERIFY_FAILED: String = "WIRELESS_VERIFY_FAILED"
        const val REASON_TRANSPORT_UNBOUND: String = "WIRELESS_TLS_TRANSPORT_UNBOUND"
        const val REASON_SPAKE2_UNBOUND: String = AdbPairingErrorCodes.ERR_SPAKE2_UNBOUND
        const val REASON_PROTOCOL_ERROR: String = AdbPairingErrorCodes.ERR_PROTOCOL_VIOLATION
        const val REASON_NOT_CONNECTED: String = "WIRELESS_NOT_CONNECTED"
        const val REASON_CANCELLED: String = "WIRELESS_CANCELLED"
        const val REASON_DISPOSED: String = "WIRELESS_DISPOSED"
    }
}

/**
 * Deterministic state-machine coordinator validating legal [WirelessPairingState] transitions.
 *
 * Canonical path: `Idle -> Discovering -> Pairing -> Verifying -> Paired | Failed`.
 */
class WirelessPairingStateMachine(
    initial: WirelessPairingState = WirelessPairingState.Idle,
) {
    private val lock = Any()
    private var state: WirelessPairingState = initial

    fun current(): WirelessPairingState = synchronized(lock) { state }

    fun canTransition(from: WirelessPairingState, to: WirelessPairingState): Boolean = when (from) {
        WirelessPairingState.Idle ->
            to is WirelessPairingState.Discovering ||
                to is WirelessPairingState.Pairing ||
                to is WirelessPairingState.Verifying ||
                to is WirelessPairingState.Failed

        WirelessPairingState.Discovering ->
            to is WirelessPairingState.Pairing ||
                to is WirelessPairingState.Idle ||
                to is WirelessPairingState.Failed

        is WirelessPairingState.Pairing ->
            to is WirelessPairingState.Verifying ||
                to is WirelessPairingState.Failed ||
                to is WirelessPairingState.Idle

        is WirelessPairingState.Verifying ->
            to is WirelessPairingState.Paired ||
                to is WirelessPairingState.Failed ||
                to is WirelessPairingState.Idle

        is WirelessPairingState.Paired ->
            to is WirelessPairingState.Idle ||
                to is WirelessPairingState.Failed ||
                to is WirelessPairingState.Pairing ||
                to is WirelessPairingState.Verifying

        is WirelessPairingState.Failed ->
            to is WirelessPairingState.Idle ||
                to is WirelessPairingState.Discovering ||
                to is WirelessPairingState.Pairing ||
                to is WirelessPairingState.Verifying
    }

    fun transitionTo(next: WirelessPairingState): WirelessPairingState = synchronized(lock) {
        val allowed = canTransition(state, next)
        check(allowed) { "Illegal wireless pairing transition: $state -> $next" }
        state = next
        next
    }

    fun tryTransitionTo(next: WirelessPairingState): Boolean = synchronized(lock) {
        if (!canTransition(state, next)) return@synchronized false
        state = next
        true
    }

    fun reset(): WirelessPairingState = synchronized(lock) {
        state = WirelessPairingState.Idle
        state
    }
}

/**
 * Production-ready coordinator implementing NSD discovery, strict 6-digit pairing validation,
 * framed TLS handshake/verification lifecycle, redacted error reporting, and idempotent disposal.
 */
class DefaultWirelessAdbPairingClient(
    private val transportFactory: WirelessSocketTransportFactory,
    private val discoveryHelper: WirelessAdbNsdDiscoveryHelper? = null,
    private val stateMachine: WirelessPairingStateMachine = WirelessPairingStateMachine(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val allowLocalLan: Boolean = true,
    private val pairingTransportFactory: ((WirelessPairingTarget, CredentialRef, Long) -> AdbPairingTransport)? = null,
    private val spake2SessionFactory: Spake2SessionFactory = UnboundSpake2SessionFactory,
    private val localPeerInfoProvider: () -> PeerInfo = { PeerInfo.rsaPublicKey(ByteArray(0)) },
) : WirelessAdbPairingClient {

    constructor(
        tlsContextFactory: TlsContextFactory,
        discoveryHelper: WirelessAdbNsdDiscoveryHelper? = null,
        stateMachine: WirelessPairingStateMachine = WirelessPairingStateMachine(),
        clockMs: () -> Long = System::currentTimeMillis,
        allowLocalLan: Boolean = true,
        spake2SessionFactory: Spake2SessionFactory = UnboundSpake2SessionFactory,
        localPeerInfoProvider: () -> PeerInfo = { PeerInfo.rsaPublicKey(ByteArray(0)) },
    ) : this(
        transportFactory = tlsContextFactory.asWirelessTransportFactory(allowLocalLan = allowLocalLan),
        discoveryHelper = discoveryHelper,
        stateMachine = stateMachine,
        clockMs = clockMs,
        allowLocalLan = allowLocalLan,
        pairingTransportFactory = { target, keyRef, timeoutMs ->
            TlsAdbPairingTransport.connect(
                target = target,
                timeoutMs = timeoutMs,
                sslSocketFactory = tlsContextFactory.createContext(keyRef).socketFactory,
                allowLocalLan = allowLocalLan,
            )
        },
        spake2SessionFactory = spake2SessionFactory,
        localPeerInfoProvider = localPeerInfoProvider,
    )
    private val transportLock = Any()
    private var activeTransport: WirelessSocketTransport? = null
    private val disposed = AtomicBoolean(false)

    override fun currentState(): WirelessPairingState = stateMachine.current()

    override suspend fun discoverTarget(timeoutMs: Long): WirelessPairingTarget? =
        runDiscovery(timeoutMs = timeoutMs, connectService = false)

    override suspend fun discoverConnectTarget(timeoutMs: Long): WirelessPairingTarget? =
        runDiscovery(timeoutMs = timeoutMs, connectService = true)

    private suspend fun runDiscovery(
        timeoutMs: Long,
        connectService: Boolean,
    ): WirelessPairingTarget? {
        if (disposed.get()) return null
        val helper = discoveryHelper ?: return null
        stateMachine.tryTransitionTo(WirelessPairingState.Discovering)
        return try {
            val found = if (connectService) {
                helper.discoverConnectTarget(timeoutMs)
            } else {
                helper.discoverPairingTarget(timeoutMs)
            }
            if (found != null) {
                stateMachine.tryTransitionTo(WirelessPairingState.Idle)
                found
            } else {
                stateMachine.tryTransitionTo(
                    WirelessPairingState.Failed(
                        reasonCode = WirelessAdbPairingClient.REASON_DISCOVERY_TIMEOUT,
                        retryable = true,
                    ),
                )
                null
            }
        } catch (cancel: CancellationException) {
            stateMachine.reset()
            throw cancel
        } catch (err: Exception) {
            stateMachine.tryTransitionTo(
                WirelessPairingState.Failed.redacted(
                    reasonCode = WirelessAdbPairingClient.REASON_DISCOVERY_TIMEOUT,
                    retryable = true,
                    rawDetail = err.message,
                ),
            )
            null
        }
    }

    override suspend fun pair(request: WirelessPairingRequest): WirelessPairingState {
        try {
            if (disposed.get()) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_DISPOSED,
                    retryable = false,
                )
            }
            if (!WirelessPairingCodeValidator.isValid(request.pairingCode)) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                    retryable = true,
                    rawDetail = "Pairing code must be exactly 6 ASCII digits",
                    transientSecrets = listOf(request.pairingCode),
                )
            }
            if (!WirelessLoopbackPolicy.isTargetAllowed(request.target, allowLocalLan = allowLocalLan)) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_TARGET_REJECTED,
                    retryable = false,
                    rawDetail = "Target host outside loopback/local policy",
                    transientSecrets = listOf(request.pairingCode),
                )
            }

            if (spake2SessionFactory === UnboundSpake2SessionFactory) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_SPAKE2_UNBOUND,
                    retryable = false,
                    rawDetail = "SPAKE2 crypto backend is not bound",
                    transientSecrets = listOf(request.pairingCode),
                )
            }
            val openPairingTransport = pairingTransportFactory
                ?: return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_TRANSPORT_UNBOUND,
                    retryable = false,
                    rawDetail = "AOSP pairing TLS transport is not bound",
                    transientSecrets = listOf(request.pairingCode),
                )

            closeActiveTransport()
            stateMachine.transitionTo(WirelessPairingState.Pairing(request.target))

            val pairingTransport = try {
                openPairingTransport(request.target, request.keyRef, request.timeoutMs)
            } catch (err: Exception) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_HANDSHAKE_FAILED,
                    retryable = true,
                    rawDetail = err.message,
                    transientSecrets = listOf(request.pairingCode),
                )
            }

            val pairingOutcome = try {
                val localPeerInfo = localPeerInfoProvider()
                try {
                    AdbPairingProtocolRunner(spake2SessionFactory).execute(
                        transport = pairingTransport,
                        pairingCode = request.pairingCode,
                        localPeerInfo = localPeerInfo,
                        timeoutMs = request.timeoutMs,
                    )
                } finally {
                    localPeerInfo.clear()
                }
            } catch (cancel: CancellationException) {
                runCatching { pairingTransport.close() }
                stateMachine.reset()
                throw cancel
            } catch (err: Exception) {
                runCatching { pairingTransport.close() }
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_PROTOCOL_ERROR,
                    retryable = true,
                    rawDetail = err.message,
                    transientSecrets = listOf(request.pairingCode),
                )
            } finally {
                runCatching { pairingTransport.close() }
            }

            when (pairingOutcome) {
                is AdbPairingResult.Failure -> {
                    return fail(
                        reasonCode = pairingOutcome.reasonCode,
                        retryable = pairingOutcome.retryable,
                        rawDetail = pairingOutcome.detail,
                        transientSecrets = listOf(request.pairingCode),
                    )
                }

                is AdbPairingResult.Success -> {
                    pairingOutcome.peerInfo.clear()
                }
            }

            // Pairing succeeded cryptographically; now verify uid=2000 over the TLS connect transport.
            stateMachine.transitionTo(WirelessPairingState.Verifying(request.target))
            val transport = try {
                transportFactory.open(request.target, request.keyRef, request.timeoutMs)
            } catch (err: Exception) {
                return fail(
                    reasonCode = WirelessAdbPairingClient.REASON_VERIFY_FAILED,
                    retryable = true,
                    rawDetail = err.message,
                    transientSecrets = listOf(request.pairingCode),
                )
            }

            return try {
                verifyAndPromote(
                    transport = transport,
                    keyRef = request.keyRef,
                    timeoutMs = request.timeoutMs,
                    transientSecrets = listOf(request.pairingCode),
                )
            } catch (cancel: CancellationException) {
                runCatching { transport.close() }
                stateMachine.reset()
                throw cancel
            } catch (err: Exception) {
                runCatching { transport.close() }
                fail(
                    reasonCode = WirelessAdbPairingClient.REASON_VERIFY_FAILED,
                    retryable = true,
                    rawDetail = err.message,
                    transientSecrets = listOf(request.pairingCode),
                )
            }
        } finally {
            request.clearPairingCode()
        }
    }

    override suspend fun connect(keyRef: CredentialRef, host: String, port: Int): WirelessPairingState {
        if (disposed.get()) {
            return fail(WirelessAdbPairingClient.REASON_DISPOSED, retryable = false)
        }
        val target = WirelessPairingTarget(host = host, port = port)
        if (!WirelessLoopbackPolicy.isTargetAllowed(target, allowLocalLan = allowLocalLan)) {
            return fail(WirelessAdbPairingClient.REASON_TARGET_REJECTED, retryable = false)
        }

        closeActiveTransport()
        stateMachine.transitionTo(WirelessPairingState.Verifying(target))
        val transport = try {
            transportFactory.open(target, keyRef, WirelessPairingRequest.DEFAULT_TIMEOUT_MS)
        } catch (err: Exception) {
            return fail(
                reasonCode = WirelessAdbPairingClient.REASON_HANDSHAKE_FAILED,
                retryable = true,
                rawDetail = err.message,
            )
        }
        return try {
            verifyAndPromote(
                transport = transport,
                keyRef = keyRef,
                timeoutMs = WirelessPairingRequest.DEFAULT_TIMEOUT_MS,
            )
        } catch (cancel: CancellationException) {
            runCatching { transport.close() }
            stateMachine.reset()
            throw cancel
        } catch (err: Exception) {
            runCatching { transport.close() }
            fail(
                reasonCode = WirelessAdbPairingClient.REASON_VERIFY_FAILED,
                retryable = true,
                rawDetail = err.message,
            )
        }
    }

    private fun verifyAndPromote(
        transport: WirelessSocketTransport,
        keyRef: CredentialRef,
        timeoutMs: Long,
        transientSecrets: Collection<CharArray> = emptyList(),
    ): WirelessPairingState {
        transport.sendFrame(WirelessFrame.utf8(WirelessFrameType.VERIFY_UID, "id -u"))
        val verifyReply = transport.receiveFrame(timeoutMs)
        if (verifyReply.type != WirelessFrameType.VERIFY_UID) {
            runCatching { transport.close() }
            return fail(
                reasonCode = WirelessAdbPairingClient.REASON_VERIFY_FAILED,
                retryable = false,
                rawDetail = "Unexpected verification frame type",
                transientSecrets = transientSecrets,
            )
        }
        val parts = verifyReply.payloadAsUtf8().trim().split("|")
        val uid = parts.getOrNull(0)?.toIntOrNull()
        val version = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: DEFAULT_TRANSPORT_VERSION
        if (uid != WirelessPairingRequest.SHELL_UID) {
            runCatching { transport.close() }
            return fail(
                reasonCode = WirelessAdbPairingClient.REASON_VERIFY_FAILED,
                retryable = false,
                rawDetail = "Peer shell UID mismatch",
                transientSecrets = transientSecrets,
            )
        }
        synchronized(transportLock) {
            activeTransport = transport
        }
        return stateMachine.transitionTo(
            WirelessPairingState.Paired(
                keyRef = keyRef,
                shellUid = uid,
                pairedAtMs = clockMs(),
                transportVersion = version,
            ),
        )
    }

    override suspend fun executeShell(
        command: String,
        args: List<String>,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): WirelessShellOutcome {
        val startMs = clockMs()
        val transport = synchronized(transportLock) { activeTransport }
        if (disposed.get() || transport == null || !transport.isConnected) {
            return WirelessShellOutcome(
                exitCode = 127,
                stdout = "",
                stderr = WirelessAdbPairingClient.REASON_NOT_CONNECTED,
                truncated = false,
                timedOut = false,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
            )
        }
        return try {
            val payload = (listOf(command) + args).joinToString("\u0000")
            transport.sendFrame(WirelessFrame.utf8(WirelessFrameType.SHELL_EXEC, payload))
            val reply = transport.receiveFrame(timeoutMs)
            val durationMs = (clockMs() - startMs).coerceAtLeast(0L)
            when (reply.type) {
                WirelessFrameType.SHELL_OUTPUT -> {
                    val raw = reply.payloadAsUtf8()
                    val firstSep = raw.indexOf('\n')
                    val exitCode = if (firstSep > 0) raw.substring(0, firstSep).toIntOrNull() ?: 0 else 0
                    val body = if (firstSep >= 0) raw.substring(firstSep + 1) else raw
                    val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
                    val truncated = bodyBytes.size > maxOutputBytes
                    val boundedStdout = if (truncated) {
                        String(bodyBytes, 0, maxOutputBytes, StandardCharsets.UTF_8)
                    } else {
                        body
                    }
                    WirelessShellOutcome(
                        exitCode = exitCode,
                        stdout = boundedStdout,
                        stderr = "",
                        truncated = truncated,
                        timedOut = false,
                        durationMs = durationMs,
                    )
                }

                WirelessFrameType.ERROR -> WirelessShellOutcome(
                    exitCode = 1,
                    stdout = "",
                    stderr = WirelessErrorRedactor.redact(reply.payloadAsUtf8()) ?: "SHELL_EXEC_ERROR",
                    truncated = false,
                    timedOut = false,
                    durationMs = durationMs,
                )

                else -> WirelessShellOutcome(
                    exitCode = 1,
                    stdout = "",
                    stderr = "UNEXPECTED_SHELL_FRAME",
                    truncated = false,
                    timedOut = false,
                    durationMs = durationMs,
                )
            }
        } catch (err: Exception) {
            val isTimeout = err.javaClass.simpleName.contains("Timeout", ignoreCase = true)
            WirelessShellOutcome(
                exitCode = if (isTimeout) 124 else 1,
                stdout = "",
                stderr = if (isTimeout) {
                    "SHELL_EXEC_TIMEOUT"
                } else {
                    WirelessErrorRedactor.redact(err.message) ?: "SHELL_EXEC_IO_ERROR"
                },
                truncated = false,
                timedOut = isTimeout,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
            )
        }
    }

    override fun cancelActive(commandId: String?) {
        closeActiveTransport()
    }

    override fun disconnect() {
        closeActiveTransport()
        stateMachine.reset()
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        disconnect()
    }

    private fun closeActiveTransport() {
        val toClose = synchronized(transportLock) {
            val current = activeTransport
            activeTransport = null
            current
        }
        if (toClose != null) {
            runCatching { toClose.sendFrame(WirelessFrame(WirelessFrameType.CLOSE, ByteArray(0))) }
            runCatching { toClose.close() }
        }
    }

    private fun fail(
        reasonCode: String,
        retryable: Boolean,
        rawDetail: String? = null,
        transientSecrets: Collection<CharArray> = emptyList(),
    ): WirelessPairingState.Failed {
        val failure = WirelessPairingState.Failed.redacted(
            reasonCode = reasonCode,
            retryable = retryable,
            rawDetail = rawDetail,
            transientSecrets = transientSecrets,
        )
        if (!stateMachine.tryTransitionTo(failure)) {
            stateMachine.reset()
            stateMachine.tryTransitionTo(failure)
        }
        return failure
    }

    companion object {
        const val DEFAULT_TRANSPORT_VERSION: String = "hyzuku-wireless-adb/1"
        const val AOSP_PAIRING_TRANSPORT_VERSION: String = "aosp-adb-pairing/1"
    }
}

/**
 * Default safe stub used before a TLS pairing transport implementation is attached.
 */
class UnboundWirelessAdbPairingClient : WirelessAdbPairingClient {
    private val stateMachine = WirelessPairingStateMachine()

    override fun currentState(): WirelessPairingState = stateMachine.current()

    override suspend fun discoverTarget(timeoutMs: Long): WirelessPairingTarget? = null

    override suspend fun pair(request: WirelessPairingRequest): WirelessPairingState {
        return try {
            if (!WirelessPairingCodeValidator.isValid(request.pairingCode)) {
                val failure = WirelessPairingState.Failed.redacted(
                    reasonCode = WirelessAdbPairingClient.REASON_INVALID_PAIRING_CODE,
                    retryable = true,
                    rawDetail = "Pairing code must be exactly 6 ASCII digits",
                    transientSecrets = listOf(request.pairingCode),
                )
                if (!stateMachine.tryTransitionTo(failure)) {
                    stateMachine.reset()
                    stateMachine.transitionTo(failure)
                }
                failure
            } else {
                val failure = WirelessPairingState.Failed(
                    reasonCode = WirelessAdbPairingClient.REASON_TRANSPORT_UNBOUND,
                    retryable = false,
                )
                if (!stateMachine.tryTransitionTo(failure)) {
                    stateMachine.reset()
                    stateMachine.transitionTo(failure)
                }
                failure
            }
        } finally {
            request.clearPairingCode()
        }
    }

    override suspend fun connect(keyRef: CredentialRef, host: String, port: Int): WirelessPairingState {
        val failure = WirelessPairingState.Failed(
            reasonCode = WirelessAdbPairingClient.REASON_TRANSPORT_UNBOUND,
            retryable = false,
        )
        if (!stateMachine.tryTransitionTo(failure)) {
            stateMachine.reset()
            stateMachine.transitionTo(failure)
        }
        return failure
    }

    override suspend fun executeShell(
        command: String,
        args: List<String>,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): WirelessShellOutcome = WirelessShellOutcome(
        exitCode = 127,
        stdout = "",
        stderr = WirelessAdbPairingClient.REASON_TRANSPORT_UNBOUND,
        truncated = false,
        timedOut = false,
        durationMs = 0L,
    )

    override fun cancelActive(commandId: String?) = Unit

    override fun disconnect() {
        stateMachine.reset()
    }
}
