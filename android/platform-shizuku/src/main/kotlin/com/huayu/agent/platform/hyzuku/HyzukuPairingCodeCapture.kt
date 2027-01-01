package com.huayu.agent.platform.hyzuku

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Origin channel for a transiently captured 6-digit Wireless Debugging pairing code.
 */
enum class PairingCodeSource {
    ACCESSIBILITY_DIALOG,
    NOTIFICATION_REMOTE_INPUT,
    CLIPBOARD,
}

/**
 * Single-use, redacted in-memory wrapper for a captured 6-digit ASCII pairing code.
 *
 * Security invariants:
 * - Never persisted to disk or emitted to logs.
 * - [toString] always redacts the digits.
 * - [consume] transfers a copy once and zeroes the internal buffer immediately.
 */
class CapturedPairingCode(
    code: CharArray,
    val source: PairingCodeSource,
    val capturedAtMs: Long,
) : Closeable {
    private val digits: CharArray = code.copyOf()
    private val cleared = AtomicBoolean(false)

    init {
        require(WirelessPairingCodeValidator.isValid(digits)) {
            "Captured pairing code must be exactly 6 ASCII digits"
        }
    }

    val isCleared: Boolean
        get() = cleared.get()

    /**
     * Returns a copy of the 6-digit code once and immediately zeroes the internal buffer.
     * Returns `null` if already consumed or cleared.
     */
    fun consume(): CharArray? {
        if (!cleared.compareAndSet(false, true)) return null
        val copy = digits.copyOf()
        digits.fill('\u0000')
        return copy
    }

    /**
     * Executes [block] with the transient 6-digit code and guarantees both copies are zeroed.
     */
    fun <R> useCode(block: (CharArray) -> R): R? {
        val transient = consume() ?: return null
        return try {
            block(transient)
        } finally {
            transient.fill('\u0000')
        }
    }

    override fun close() {
        if (cleared.compareAndSet(false, true)) {
            digits.fill('\u0000')
        }
    }

    override fun toString(): String =
        "CapturedPairingCode(source=$source, capturedAtMs=$capturedAtMs, cleared=${cleared.get()}, value=[REDACTED])"
}

/**
 * Redacted lifecycle state of the one-shot pairing code capture coordinator.
 */
sealed interface PairingCaptureState {
    data object Disarmed : PairingCaptureState
    data class Armed(val deadlineMs: Long) : PairingCaptureState
    data class Captured(val source: PairingCodeSource, val capturedAtMs: Long) : PairingCaptureState
    data object TimedOut : PairingCaptureState
}

/**
 * Pure-JVM context-aware extractor for 6-digit Wireless Debugging pairing codes.
 * Strictly avoids false positives from timestamps, IP:port pairs, IDs, or longer numeric strings.
 */
object WirelessPairingTextExtractor {
    private val PAIRING_CONTEXT_KEYWORDS = listOf(
        "wi-fi pairing code",
        "wifi pairing code",
        "pair with pairing code",
        "pair device with pairing code",
        "pairing code",
        "wireless debugging",
        "配对码",
        "使用配对码配对",
        "无线调试",
        "wlan 配对码",
        "wlan配对码",
        "配对设备",
    )

    private val PAIRING_LABEL_REGEX = Regex(
        pattern = """(?i)(wi-?fi\s+pairing\s+code|pairing\s+code|wlan\s*配对码|配对码)\s*[:：=]?\s*$""",
    )

    private val LABELED_CODE_REGEX = Regex(
        pattern = """(?i)(?:wi-?fi\s+pairing\s+code|pairing\s+code|wlan\s*配对码|配对码)\s*[:：=\s]\s*(\d{6})(?![A-Za-z0-9])""",
    )

    private val SIX_DIGIT_CANDIDATE_REGEX = Regex("""(?<![A-Za-z0-9])(\d{6})(?![A-Za-z0-9])""")

    private val DISALLOWED_PRECEDING_LABEL_REGEX = Regex(
        pattern = """(?i)(?:\b(?:port|ip|addr|address|version|ver|build|pid|uid|id)\b|端口|地址|版本)\s*[:：=\s]*$""",
    )

    /**
     * Parses a strict standalone 6-digit ASCII numeric code (for RemoteInput or clipboard).
     * Allows only leading/trailing ASCII whitespace; rejects everything else.
     */
    fun extractStrictSixDigits(raw: CharSequence?): CharArray? {
        if (raw == null) return null
        val trimmed = trimAsciiWhitespace(raw)
        if (trimmed.size != WirelessPairingCodeValidator.REQUIRED_LENGTH) {
            trimmed.fill('\u0000')
            return null
        }
        if (!WirelessPairingCodeValidator.isValid(trimmed)) {
            trimmed.fill('\u0000')
            return null
        }
        return trimmed
    }

    /**
     * Returns `true` when [texts] carry Wireless Debugging pairing dialog context.
     */
    fun hasPairingDialogContext(texts: List<String>): Boolean =
        texts.any { text ->
            val lower = text.lowercase()
            PAIRING_CONTEXT_KEYWORDS.any { keyword -> lower.contains(keyword) }
        }

    /**
     * Extracts a 6-digit pairing code from Accessibility dialog node texts ONLY when
     * Wireless Debugging pairing context is present.
     */
    fun extractFromDialogContext(texts: List<String>): CharArray? {
        if (texts.isEmpty() || !hasPairingDialogContext(texts)) return null

        // Pass 1: inline labeled match (e.g. "Wi-Fi pairing code: 482913" or "配对码：482913").
        for (text in texts) {
            val match = LABELED_CODE_REGEX.find(text) ?: continue
            val candidate = match.groupValues[1]
            if (isSafeCandidate(text, match.groups[1]!!.range)) {
                val chars = candidate.toCharArray()
                if (WirelessPairingCodeValidator.isValid(chars)) return chars
            }
        }

        // Pass 2: label node immediately followed by a standalone 6-digit node.
        for (i in 0 until texts.lastIndex) {
            if (PAIRING_LABEL_REGEX.containsMatchIn(texts[i].trim())) {
                val nextChars = extractStrictSixDigits(texts[i + 1])
                if (nextChars != null) return nextChars
            }
        }

        // Pass 3: standalone safe 6-digit candidate elsewhere in the verified pairing dialog.
        for (text in texts) {
            for (match in SIX_DIGIT_CANDIDATE_REGEX.findAll(text)) {
                val group = match.groups[1] ?: continue
                if (!isSafeCandidate(text, group.range)) continue
                val chars = group.value.toCharArray()
                if (WirelessPairingCodeValidator.isValid(chars)) return chars
            }
        }

        return null
    }

    private fun isSafeCandidate(text: String, range: IntRange): Boolean {
        val start = range.first
        val endExclusive = range.last + 1

        // Reject IP:port, decimals, ratios, hyphenated dates/tokens (e.g. 192.168.1.5:123456, 12-345678).
        if (start > 0) {
            val prev = text[start - 1]
            if (prev == '.' || prev == '-' || prev == '/' || prev == '_') return false
            if (prev == ':' && start >= 2 && text[start - 2].isDigit()) return false
        }
        if (endExclusive < text.length) {
            val next = text[endExclusive]
            if (next == '.' || next == '-' || next == '/' || next == '_') return false
            if (next == ':' && endExclusive + 1 < text.length && text[endExclusive + 1].isDigit()) return false
        }

        // Reject explicitly non-pairing labels immediately preceding the number.
        val prefixWindowStart = (start - 24).coerceAtLeast(0)
        val prefix = text.substring(prefixWindowStart, start)
        if (DISALLOWED_PRECEDING_LABEL_REGEX.containsMatchIn(prefix)) return false

        // Reject digits embedded in a longer numeric timestamp like HH:MM:SS or 12:34:567890.
        if (start >= 3 && text[start - 1] == ':' && text[start - 2].isDigit() && text[start - 3].isDigit()) {
            return false
        }

        return true
    }

    private fun trimAsciiWhitespace(raw: CharSequence): CharArray {
        var left = 0
        var right = raw.length - 1
        while (left <= right && isAsciiWhitespace(raw[left])) left++
        while (right >= left && isAsciiWhitespace(raw[right])) right--
        if (left > right) return CharArray(0)
        val out = CharArray(right - left + 1)
        for (i in out.indices) {
            out[i] = raw[left + i]
        }
        return out
    }

    private fun isAsciiWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'
}

/**
 * Thread-safe, one-shot coordinator spanning all three zero-typing pairing code capture layers:
 * 1. One-shot Accessibility dialog extraction (package allowlisted, auto-disarms on capture/timeout).
 * 2. Notification `RemoteInput` inline-reply submission.
 * 3. Clipboard pure 6-digit detector (never reads clipboard unless actively armed).
 */
class HyzukuPairingCodeCaptureController(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onCaptured: ((PairingCodeSource, Long) -> Unit)? = null,
) {
    private val lock = Any()
    private var armed: Boolean = false
    private var deadlineMs: Long = 0L
    private var state: PairingCaptureState = PairingCaptureState.Disarmed
    private var pendingCode: CapturedPairingCode? = null

    val isArmed: Boolean
        get() = synchronized(lock) {
            expireIfNeededLocked()
            armed
        }

    fun currentState(): PairingCaptureState = synchronized(lock) {
        expireIfNeededLocked()
        state
    }

    /**
     * Arms one-shot capture for [timeoutMs] milliseconds (bounded to `1..MAX_ARM_TIMEOUT_MS`).
     * Clears any previous unconsumed code buffer.
     */
    fun arm(timeoutMs: Long = DEFAULT_ARM_TIMEOUT_MS): PairingCaptureState.Armed {
        require(timeoutMs > 0L) { "Capture timeoutMs must be positive" }
        val bounded = timeoutMs.coerceAtMost(MAX_ARM_TIMEOUT_MS)
        return synchronized(lock) {
            clearPendingLocked()
            val deadline = clockMs() + bounded
            armed = true
            deadlineMs = deadline
            val next = PairingCaptureState.Armed(deadline)
            state = next
            next
        }
    }

    /**
     * Immediately disarms capture and zeroes any unconsumed code buffer.
     */
    fun disarm() {
        synchronized(lock) {
            armed = false
            deadlineMs = 0L
            clearPendingLocked()
            state = PairingCaptureState.Disarmed
        }
    }

    /**
     * Layer 1: Consumes an Accessibility dialog event ONLY if armed and package is allowlisted.
     * Immediately auto-disarms on the first valid capture.
     */
    fun onAccessibilityDialog(packageName: String?, texts: List<String>): Boolean {
        if (packageName == null || packageName !in ALLOWED_PACKAGES) return false
        val capturedCallback: ((PairingCodeSource, Long) -> Unit)?
        val capturedAt: Long
        synchronized(lock) {
            expireIfNeededLocked()
            if (!armed) return false
            val extracted = WirelessPairingTextExtractor.extractFromDialogContext(texts) ?: return false
            try {
                capturedAt = clockMs()
                commitCaptureLocked(extracted, PairingCodeSource.ACCESSIBILITY_DIALOG, capturedAt)
                capturedCallback = onCaptured
            } finally {
                extracted.fill('\u0000')
            }
        }
        capturedCallback?.invoke(PairingCodeSource.ACCESSIBILITY_DIALOG, capturedAt)
        return true
    }

    /**
     * Layer 2: Accepts a `RemoteInput` inline-reply submission ONLY while armed.
     * Immediately auto-disarms on the first valid capture.
     */
    fun onRemoteInputReply(rawInput: CharSequence?): Boolean {
        val capturedCallback: ((PairingCodeSource, Long) -> Unit)?
        val capturedAt: Long
        synchronized(lock) {
            expireIfNeededLocked()
            if (!armed) return false
            val extracted = HyzukuPairingNotificationHelper.parseReplyCode(rawInput) ?: return false
            try {
                capturedAt = clockMs()
                commitCaptureLocked(extracted, PairingCodeSource.NOTIFICATION_REMOTE_INPUT, capturedAt)
                capturedCallback = onCaptured
            } finally {
                extracted.fill('\u0000')
            }
        }
        capturedCallback?.invoke(PairingCodeSource.NOTIFICATION_REMOTE_INPUT, capturedAt)
        return true
    }

    /**
     * Layer 3: Checks clipboard content ONLY when armed.
     * [readClipboardText] is never invoked while disarmed or timed out.
     */
    fun onClipboardCheck(readClipboardText: () -> CharSequence?): Boolean {
        val capturedCallback: ((PairingCodeSource, Long) -> Unit)?
        val capturedAt: Long
        synchronized(lock) {
            expireIfNeededLocked()
            if (!armed) return false
            val raw = readClipboardText() ?: return false
            val extracted = HyzukuPairingClipboardDetector.parseClipboardCandidate(raw) ?: return false
            try {
                capturedAt = clockMs()
                commitCaptureLocked(extracted, PairingCodeSource.CLIPBOARD, capturedAt)
                capturedCallback = onCaptured
            } finally {
                extracted.fill('\u0000')
            }
        }
        capturedCallback?.invoke(PairingCodeSource.CLIPBOARD, capturedAt)
        return true
    }

    /**
     * Removes and returns the single pending captured code (or `null` if none).
     */
    fun consumeCaptured(): CapturedPairingCode? = synchronized(lock) {
        val current = pendingCode
        pendingCode = null
        current
    }

    override fun toString(): String = synchronized(lock) {
        "HyzukuPairingCodeCaptureController(armed=$armed, state=$state, hasPending=${pendingCode != null})"
    }

    private fun expireIfNeededLocked() {
        if (armed && clockMs() >= deadlineMs) {
            armed = false
            deadlineMs = 0L
            clearPendingLocked()
            state = PairingCaptureState.TimedOut
        }
    }

    private fun commitCaptureLocked(
        digits: CharArray,
        source: PairingCodeSource,
        timestampMs: Long,
    ) {
        clearPendingLocked()
        pendingCode = CapturedPairingCode(digits, source, timestampMs)
        armed = false
        deadlineMs = 0L
        state = PairingCaptureState.Captured(source, timestampMs)
    }

    private fun clearPendingLocked() {
        pendingCode?.close()
        pendingCode = null
    }

    companion object {
        val ALLOWED_PACKAGES: Set<String> = setOf(
            "com.android.settings",
            "com.android.systemui",
        )
        const val DEFAULT_ARM_TIMEOUT_MS: Long = 60_000L
        const val MAX_ARM_TIMEOUT_MS: Long = 300_000L
    }
}

/**
 * Layer 1 Android AccessibilityService helper that captures the 6-digit Wireless Debugging
 * pairing code ONLY while [controller] is armed and only from system Settings / SystemUI.
 *
 * Security invariants:
 * - Zero logging of Accessibility node texts or pairing codes.
 * - Immediately returns when disarmed or outside [HyzukuPairingCodeCaptureController.ALLOWED_PACKAGES].
 * - Bounded DFS prevents ANR / excessive memory traversal.
 */
class HyzukuPairingAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val activeController = controller
        if (!activeController.isArmed) return
        val packageName = event.packageName?.toString() ?: return
        if (packageName !in HyzukuPairingCodeCaptureController.ALLOWED_PACKAGES) return

        val collected = ArrayList<String>(16)
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            collectBoundedTexts(root, depth = 0, out = collected)
        } else {
            for (item in event.text) {
                val str = item?.toString()?.trim()
                if (!str.isNullOrEmpty()) {
                    collected.add(str)
                    if (collected.size >= MAX_COLLECTED_NODES) break
                }
            }
        }
        if (collected.isNotEmpty()) {
            activeController.onAccessibilityDialog(packageName, collected)
        }
    }

    override fun onInterrupt() {
        // No-op: never retain state or log events.
    }

    private fun collectBoundedTexts(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: MutableList<String>,
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_COLLECTED_NODES) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            out.add(text)
            if (out.size >= MAX_COLLECTED_NODES) return
        }
        val contentDesc = node.contentDescription?.toString()?.trim()
        if (!contentDesc.isNullOrEmpty() && contentDesc != text) {
            out.add(contentDesc)
            if (out.size >= MAX_COLLECTED_NODES) return
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_COLLECTED_NODES) break
            val child = node.getChild(i) ?: continue
            try {
                collectBoundedTexts(child, depth + 1, out)
            } finally {
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }
    }

    companion object {
        const val MAX_TREE_DEPTH: Int = 12
        const val MAX_COLLECTED_NODES: Int = 64

        @Volatile
        var controller: HyzukuPairingCodeCaptureController = HyzukuPairingCodeCaptureController()
    }
}

/**
 * Layer 2 notification inline-reply (`RemoteInput`) builder and strict parser helper.
 * Lets users enter or paste the 6-digit pairing code directly over System Settings.
 */
object HyzukuPairingNotificationHelper {
    const val CHANNEL_ID: String = "hyzuku_pairing_capture"
    const val NOTIFICATION_ID: Int = 0x4859_5001
    const val ACTION_SUBMIT_PAIRING_CODE: String = "com.huayu.agent.hyzuku.ACTION_SUBMIT_PAIRING_CODE"
    const val ACTION_DISARM_CAPTURE: String = "com.huayu.agent.hyzuku.ACTION_DISARM_CAPTURE"
    const val KEY_REMOTE_INPUT_CODE: String = "hyzuku_pairing_code_input"

    /**
     * Pure-JVM strict parser for inline-reply input. Returns a fresh 6-char ASCII digit array or `null`.
     */
    fun parseReplyCode(rawReply: CharSequence?): CharArray? =
        WirelessPairingTextExtractor.extractStrictSixDigits(rawReply)

    /**
     * Extracts and validates the 6-digit pairing code from a `RemoteInput` broadcast/service [Intent].
     */
    fun extractReplyCode(intent: Intent?): CharArray? {
        if (intent == null) return null
        val bundle = RemoteInput.getResultsFromIntent(intent) ?: return null
        val raw = bundle.getCharSequence(KEY_REMOTE_INPUT_CODE)
        return parseReplyCode(raw)
    }

    /**
     * Ensures the low-noise pairing capture notification channel exists on API 26+.
     */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.hyzuku_pairing_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        )
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    /**
     * Builds the inline-reply pairing notification using localized bilingual resources.
     */
    fun buildNotification(
        context: Context,
        submitPendingIntent: PendingIntent,
        disarmPendingIntent: PendingIntent? = null,
    ): Notification {
        ensureChannel(context)
        val remoteInput = RemoteInput.Builder(KEY_REMOTE_INPUT_CODE)
            .setLabel(context.getString(R.string.hyzuku_pairing_notif_reply_hint))
            .build()

        val replyAction = Notification.Action.Builder(
            null,
            context.getString(R.string.hyzuku_pairing_notif_reply_action),
            submitPendingIntent,
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(context.getString(R.string.hyzuku_pairing_notif_title))
            .setContentText(context.getString(R.string.hyzuku_pairing_notif_text))
            .setOngoing(true)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(replyAction)

        if (disarmPendingIntent != null) {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.hyzuku_pairing_notif_cancel_action),
                    disarmPendingIntent,
                ).build(),
            )
        }
        return builder.build()
    }
}

/**
 * Layer 3 clipboard 6-digit pure-numeric detector.
 * Only inspects clipboard when the capture controller is armed, and never logs clipboard text.
 */
object HyzukuPairingClipboardDetector {
    /**
     * Strict 6-digit pure ASCII numeric parser for clipboard candidates.
     */
    fun parseClipboardCandidate(raw: CharSequence?): CharArray? =
        WirelessPairingTextExtractor.extractStrictSixDigits(raw)

    /**
     * Checks a custom clipboard reader lambda strictly when [controller] is armed.
     */
    fun detectIfArmed(
        controller: HyzukuPairingCodeCaptureController,
        readClipboardText: () -> CharSequence?,
    ): Boolean = controller.onClipboardCheck(readClipboardText)

    /**
     * Checks Android's [ClipboardManager] strictly when [controller] is armed.
     */
    fun detectIfArmed(
        controller: HyzukuPairingCodeCaptureController,
        clipboardManager: ClipboardManager,
    ): Boolean = controller.onClipboardCheck {
        runCatching {
            val clip = clipboardManager.primaryClip ?: return@runCatching null
            if (clip.itemCount <= 0) return@runCatching null
            clip.getItemAt(0)?.text
        }.getOrNull()
    }
}
