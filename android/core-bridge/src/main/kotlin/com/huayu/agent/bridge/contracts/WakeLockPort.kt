package com.huayu.agent.bridge.contracts

/**
 * Opaque lease token representing a single reference-counted wake lock acquisition.
 */
@JvmInline
value class WakeLockToken(val id: Long) {
    init {
        require(id > 0L) { "WakeLockToken id must be positive" }
    }
}

/**
 * Reference-counted `WakeLock` port implemented by `android/platform-keepalive`.
 * Every [acquire] MUST be paired with exactly one [release] (including on exception paths).
 */
interface WakeLockPort {
    fun acquire(tag: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): WakeLockToken
    fun release(token: WakeLockToken): Boolean
    fun activeHoldCount(): Int
    fun releaseAllForTag(tag: String): Int

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10L * 60L * 1000L
    }
}

/**
 * Guarantees paired [WakeLockPort.acquire] / [WakeLockPort.release] across normal and error exits.
 */
inline fun <T> WakeLockPort.withWakeLock(
    tag: String,
    timeoutMs: Long = WakeLockPort.DEFAULT_TIMEOUT_MS,
    block: () -> T,
): T {
    val token = acquire(tag = tag, timeoutMs = timeoutMs)
    return try {
        block()
    } finally {
        release(token)
    }
}
