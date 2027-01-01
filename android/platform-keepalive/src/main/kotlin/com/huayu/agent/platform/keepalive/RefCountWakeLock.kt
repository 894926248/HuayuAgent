package com.huayu.agent.platform.keepalive

import android.os.PowerManager
import com.huayu.agent.bridge.contracts.WakeLockPort
import com.huayu.agent.bridge.contracts.WakeLockToken

/**
 * Abstraction over the OS wake lock handle so [RefCountWakeLock] remains deterministic
 * and testable without Robolectric or hidden Android state.
 */
interface WakeLockBackend {
    fun acquirePlatform(timeoutMs: Long)
    fun releasePlatform()
    fun isPlatformHeld(): Boolean
}

/**
 * Production backend backed by [PowerManager.PARTIAL_WAKE_LOCK] with manual refcounting.
 */
class AndroidWakeLockBackend(
    powerManager: PowerManager,
    lockName: String = DEFAULT_LOCK_NAME,
) : WakeLockBackend {
    private val wakeLock: PowerManager.WakeLock = powerManager
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, lockName)
        .apply { setReferenceCounted(false) }

    override fun acquirePlatform(timeoutMs: Long) {
        wakeLock.acquire(timeoutMs)
    }

    override fun releasePlatform() {
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    override fun isPlatformHeld(): Boolean = wakeLock.isHeld

    companion object {
        const val DEFAULT_LOCK_NAME: String = "HuayuAgent:KeepAlive"
    }
}

/**
 * Thread-safe, token-tracked reference-counted [WakeLockPort].
 *
 * Guarantees:
 * - Every [acquire] returns a unique opaque [WakeLockToken] bound to its tag.
 * - Duplicate or unknown [release] calls are safe no-ops returning `false`.
 * - If the underlying OS `acquire` throws, internal lease state is rolled back cleanly.
 * - The platform wake lock is released as soon as the active lease count returns to zero,
 *   or unconditionally via [releaseAll] during service teardown.
 */
class RefCountWakeLock(
    private val backend: WakeLockBackend,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxSingleHoldMs: Long = MAX_SINGLE_HOLD_MS,
) : WakeLockPort {
    private data class HoldEntry(
        val tag: String,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private var nextTokenId: Long = 1L
    private var heldUntilMs: Long = 0L
    private val holdsByToken = LinkedHashMap<Long, HoldEntry>()
    private val tokensByTag = LinkedHashMap<String, MutableSet<Long>>()

    override fun acquire(tag: String, timeoutMs: Long): WakeLockToken {
        require(tag.isNotBlank()) { "WakeLock tag must not be blank" }
        require(timeoutMs > 0L) { "WakeLock timeoutMs must be positive" }

        val boundedTimeoutMs = timeoutMs.coerceAtMost(maxSingleHoldMs)
        val nowMs = clockMs()
        val requestedExpiryMs = safeAdd(nowMs, boundedTimeoutMs)

        synchronized(lock) {
            purgeExpiredLocked(nowMs)
            val needsPlatformAcquire = holdsByToken.isEmpty() || requestedExpiryMs > heldUntilMs
            val effectiveTimeoutMs = if (needsPlatformAcquire) {
                val maxExpiry = maxOf(requestedExpiryMs, heldUntilMs)
                (maxExpiry - nowMs).coerceAtLeast(boundedTimeoutMs).coerceAtMost(maxSingleHoldMs)
            } else {
                0L
            }

            if (needsPlatformAcquire) {
                backend.acquirePlatform(effectiveTimeoutMs)
                heldUntilMs = safeAdd(nowMs, effectiveTimeoutMs)
            }

            val tokenId = nextTokenId++
            holdsByToken[tokenId] = HoldEntry(tag = tag, expiresAtMs = requestedExpiryMs)
            tokensByTag.getOrPut(tag) { LinkedHashSet() }.add(tokenId)
            return WakeLockToken(tokenId)
        }
    }

    override fun release(token: WakeLockToken): Boolean {
        synchronized(lock) {
            val entry = holdsByToken.remove(token.id) ?: return false
            val tagSet = tokensByTag[entry.tag]
            if (tagSet != null) {
                tagSet.remove(token.id)
                if (tagSet.isEmpty()) {
                    tokensByTag.remove(entry.tag)
                }
            }
            releasePlatformIfIdleLocked(clockMs())
            return true
        }
    }

    override fun activeHoldCount(): Int {
        synchronized(lock) {
            purgeExpiredLocked(clockMs())
            releasePlatformIfIdleLocked(clockMs())
            return holdsByToken.size
        }
    }

    override fun releaseAllForTag(tag: String): Int {
        if (tag.isBlank()) return 0
        synchronized(lock) {
            val tokens = tokensByTag.remove(tag) ?: return 0
            val count = tokens.size
            for (tokenId in tokens) {
                holdsByToken.remove(tokenId)
            }
            releasePlatformIfIdleLocked(clockMs())
            return count
        }
    }

    /**
     * Releases every active lease and forces platform wake lock teardown.
     * Intended strictly for service `onDestroy` cleanup paths.
     */
    fun releaseAll(): Int {
        synchronized(lock) {
            val count = holdsByToken.size
            holdsByToken.clear()
            tokensByTag.clear()
            heldUntilMs = 0L
            runCatching { backend.releasePlatform() }
            return count
        }
    }

    private fun purgeExpiredLocked(nowMs: Long) {
        if (holdsByToken.isEmpty()) return
        val iterator = holdsByToken.entries.iterator()
        while (iterator.hasNext()) {
            val (tokenId, entry) = iterator.next()
            if (entry.expiresAtMs <= nowMs) {
                iterator.remove()
                val tagSet = tokensByTag[entry.tag]
                if (tagSet != null) {
                    tagSet.remove(tokenId)
                    if (tagSet.isEmpty()) {
                        tokensByTag.remove(entry.tag)
                    }
                }
            }
        }
    }

    private fun releasePlatformIfIdleLocked(nowMs: Long) {
        purgeExpiredLocked(nowMs)
        if (holdsByToken.isEmpty()) {
            heldUntilMs = 0L
            if (backend.isPlatformHeld()) {
                runCatching { backend.releasePlatform() }
            }
        }
    }

    private fun safeAdd(base: Long, delta: Long): Long =
        if (Long.MAX_VALUE - base < delta) Long.MAX_VALUE else base + delta

    companion object {
        const val MAX_SINGLE_HOLD_MS: Long = 30L * 60L * 1000L
    }
}
