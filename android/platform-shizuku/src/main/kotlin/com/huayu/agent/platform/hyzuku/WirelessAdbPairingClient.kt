package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef

/**
 * Target endpoint for Android Wireless Debugging (`uid=2000` shell TLS pairing).
 */
data class WirelessPairingTarget(
    val host: String,
    val port: Int,
    val serviceName: String? = null,
) {
    init {
        require(host.isNotBlank()) { "Pairing host must not be blank" }
        require(port in 1..65535) { "Pairing port must be in 1..65535" }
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

    override fun toString(): String =
        "WirelessPairingRequest(target=${target.host}:${target.port}, keyRef=$keyRef, timeoutMs=$timeoutMs)"

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
        const val SHELL_UID: Int = 2000
    }
}

/**
 * Exhaustive state machine for the built-in `Hyzuku` Wireless Debugging TLS pairing flow.
 */
sealed interface WirelessPairingState {
    data object Idle : WirelessPairingState
    data object Discovering : WirelessPairingState
    data class Pairing(val target: WirelessPairingTarget) : WirelessPairingState
    data class Paired(
        val keyRef: CredentialRef,
        val shellUid: Int = WirelessPairingRequest.SHELL_UID,
        val pairedAtMs: Long,
        val transportVersion: String? = null,
    ) : WirelessPairingState

    data class Failed(
        val reasonCode: String,
        val retryable: Boolean,
    ) : WirelessPairingState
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
 * TLS pairing and shell transport interface for `Hyzuku` Wireless Debugging mode.
 *
 * Implementations MUST wipe pairing codes after handshake completion, enforce bounded
 * timeouts/output caps, and avoid persisting plaintext credentials.
 */
interface WirelessAdbPairingClient {
    fun currentState(): WirelessPairingState
    suspend fun discoverTarget(timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS): WirelessPairingTarget?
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

    companion object {
        const val DEFAULT_DISCOVERY_TIMEOUT_MS: Long = 8_000L
    }
}

/**
 * Deterministic state-machine coordinator validating legal [WirelessPairingState] transitions.
 */
class WirelessPairingStateMachine(
    initial: WirelessPairingState = WirelessPairingState.Idle,
) {
    private val lock = Any()
    private var state: WirelessPairingState = initial

    fun current(): WirelessPairingState = synchronized(lock) { state }

    fun transitionTo(next: WirelessPairingState): WirelessPairingState = synchronized(lock) {
        val allowed = when (state) {
            WirelessPairingState.Idle ->
                next is WirelessPairingState.Discovering ||
                    next is WirelessPairingState.Pairing ||
                    next is WirelessPairingState.Paired ||
                    next is WirelessPairingState.Failed

            WirelessPairingState.Discovering ->
                next is WirelessPairingState.Pairing ||
                    next is WirelessPairingState.Idle ||
                    next is WirelessPairingState.Failed

            is WirelessPairingState.Pairing ->
                next is WirelessPairingState.Paired ||
                    next is WirelessPairingState.Failed ||
                    next is WirelessPairingState.Idle

            is WirelessPairingState.Paired ->
                next is WirelessPairingState.Idle ||
                    next is WirelessPairingState.Failed ||
                    next is WirelessPairingState.Pairing

            is WirelessPairingState.Failed ->
                next is WirelessPairingState.Idle ||
                    next is WirelessPairingState.Discovering ||
                    next is WirelessPairingState.Pairing
        }
        check(allowed) { "Illegal wireless pairing transition: $state -> $next" }
        state = next
        next
    }

    fun reset(): WirelessPairingState = synchronized(lock) {
        state = WirelessPairingState.Idle
        state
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
        request.clearPairingCode()
        return stateMachine.transitionTo(
            WirelessPairingState.Failed(
                reasonCode = "WIRELESS_TLS_TRANSPORT_UNBOUND",
                retryable = false,
            ),
        )
    }

    override suspend fun connect(keyRef: CredentialRef, host: String, port: Int): WirelessPairingState {
        return stateMachine.transitionTo(
            WirelessPairingState.Failed(
                reasonCode = "WIRELESS_TLS_TRANSPORT_UNBOUND",
                retryable = false,
            ),
        )
    }

    override suspend fun executeShell(
        command: String,
        args: List<String>,
        timeoutMs: Long,
        maxOutputBytes: Int,
    ): WirelessShellOutcome = WirelessShellOutcome(
        exitCode = 127,
        stdout = "",
        stderr = "WIRELESS_TLS_TRANSPORT_UNBOUND",
        truncated = false,
        timedOut = false,
        durationMs = 0L,
    )

    override fun cancelActive(commandId: String?) = Unit

    override fun disconnect() {
        stateMachine.reset()
    }
}
