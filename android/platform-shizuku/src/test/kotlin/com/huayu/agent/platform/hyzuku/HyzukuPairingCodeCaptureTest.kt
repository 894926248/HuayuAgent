package com.huayu.agent.platform.hyzuku

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyzukuPairingCodeCaptureTest {

    @Test
    fun accessibilityCapture_ignoresWhenDisarmed_andEnforcesPackageAllowlist() {
        val clock = AtomicLong(1_000L)
        val controller = HyzukuPairingCodeCaptureController(clockMs = clock::get)

        val validDialog = listOf("Pair device with pairing code", "Wi-Fi pairing code", "482913")

        // Disarmed ignores valid dialog from Settings.
        assertFalse(controller.onAccessibilityDialog("com.android.settings", validDialog))
        assertNull(controller.consumeCaptured())
        assertEquals(PairingCaptureState.Disarmed, controller.currentState())

        // Armed still rejects non-allowlisted packages.
        controller.arm(timeoutMs = 10_000L)
        assertFalse(controller.onAccessibilityDialog("com.example.chat", validDialog))
        assertFalse(controller.onAccessibilityDialog("com.android.chrome", validDialog))
        assertFalse(controller.onAccessibilityDialog(null, validDialog))
        assertTrue(controller.isArmed)
        assertNull(controller.consumeCaptured())

        // SystemUI is allowlisted.
        assertTrue(controller.onAccessibilityDialog("com.android.systemui", validDialog))
        assertFalse(controller.isArmed)
        val captured = controller.consumeCaptured()
        assertNotNull(captured)
        assertEquals(PairingCodeSource.ACCESSIBILITY_DIALOG, captured!!.source)
        captured.useCode { code ->
            assertArrayEquals("482913".toCharArray(), code)
        }
        assertTrue(captured.isCleared)
    }

    @Test
    fun accessibilityCapture_autoDisarmsOnFirstCaptureAndOnTimeout() {
        val clock = AtomicLong(5_000L)
        val callbackCount = AtomicInteger(0)
        var callbackSource: PairingCodeSource? = null
        val controller = HyzukuPairingCodeCaptureController(
            clockMs = clock::get,
            onCaptured = { source, _ ->
                callbackCount.incrementAndGet()
                callbackSource = source
            },
        )

        controller.arm(timeoutMs = 15_000L)
        assertTrue(
            controller.onAccessibilityDialog(
                "com.android.settings",
                listOf("无线调试", "使用配对码配对", "WLAN 配对码：731642"),
            ),
        )
        assertEquals(1, callbackCount.get())
        assertEquals(PairingCodeSource.ACCESSIBILITY_DIALOG, callbackSource)
        assertFalse(controller.isArmed)

        // Second event ignored because capture auto-disarmed immediately.
        assertFalse(
            controller.onAccessibilityDialog(
                "com.android.settings",
                listOf("Wi-Fi pairing code: 999888"),
            ),
        )
        assertEquals(1, callbackCount.get())
        val first = controller.consumeCaptured()!!
        assertEquals("731642", String(first.consume()!!))

        // Timeout auto-disarms cleanly.
        controller.arm(timeoutMs = 5_000L)
        assertTrue(controller.isArmed)
        clock.set(10_000L)
        assertFalse(controller.isArmed)
        assertEquals(PairingCaptureState.TimedOut, controller.currentState())
        assertFalse(
            controller.onAccessibilityDialog(
                "com.android.settings",
                listOf("Wi-Fi pairing code: 618293"),
            ),
        )
        assertNull(controller.consumeCaptured())
    }

    @Test
    fun contextAwareRegex_extractsValidCodes_andRejectsFalsePositives() {
        // Valid English & Chinese dialog shapes.
        assertArrayEquals(
            "482913".toCharArray(),
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Pair device with pairing code", "Wi-Fi pairing code: 482913", "192.168.1.5:41234"),
            ),
        )
        assertArrayEquals(
            "904215".toCharArray(),
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "Wi-Fi pairing code", "904215"),
            ),
        )
        assertArrayEquals(
            "618293".toCharArray(),
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("使用配对码配对", "WLAN 配对码", "618293"),
            ),
        )
        assertArrayEquals(
            "204816".toCharArray(),
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("无线调试", "配对码：204816"),
            ),
        )
        assertArrayEquals(
            "550192".toCharArray(),
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "IP address & Port", "192.168.1.20:41234", "550192"),
            ),
        )

        // Rejected: missing pairing context.
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Bank verification", "Your OTP code is 123456"),
            ),
        )

        // Rejected: timestamps, IP:port, labeled port, longer numbers, alphanumeric tokens.
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "Time 12:34:56", "Date 20270102"),
            ),
        )
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "12:345678"),
            ),
        )
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "192.168.1.10:123456"),
            ),
        )
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "Port: 123456", "端口：654321"),
            ),
        )
        assertNull(
            WirelessPairingTextExtractor.extractFromDialogContext(
                listOf("Wireless debugging", "Build 1234567", "Token ab123456", "Pairing code: 123456a"),
            ),
        )
    }

    @Test
    fun capturedCodeAndController_redactSecretsInToString_andZeroOnConsume() {
        val secret = "918273".toCharArray()
        val holder = CapturedPairingCode(secret, PairingCodeSource.CLIPBOARD, 1_234L)
        // Caller mutating original array does not corrupt holder.
        secret.fill('0')
        assertFalse(holder.toString().contains("918273"))
        assertTrue(holder.toString().contains("[REDACTED]"))

        val controller = HyzukuPairingCodeCaptureController(clockMs = { 2_000L })
        controller.arm(10_000L)
        assertTrue(controller.onRemoteInputReply("918273"))
        assertFalse(controller.toString().contains("918273"))
        assertFalse(controller.currentState().toString().contains("918273"))

        val consumed = controller.consumeCaptured()!!
        val out = consumed.consume()
        assertArrayEquals("918273".toCharArray(), out)
        assertNull(consumed.consume())
        assertTrue(consumed.isCleared)
    }

    @Test
    fun remoteInputParser_enforcesStrictSixAsciiDigits() {
        assertArrayEquals("001234".toCharArray(), HyzukuPairingNotificationHelper.parseReplyCode("001234"))
        assertArrayEquals("482913".toCharArray(), HyzukuPairingNotificationHelper.parseReplyCode("  482913\n"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode(null))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode(""))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("12345"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("1234567"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("12ab56"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("code 482913"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("４８２９１３"))
        assertNull(HyzukuPairingNotificationHelper.parseReplyCode("\u0661\u0662\u0663\u0664\u0665\u0666"))

        val controller = HyzukuPairingCodeCaptureController(clockMs = { 100L })
        assertFalse(controller.onRemoteInputReply("482913"))
        controller.arm(5_000L)
        assertFalse(controller.onRemoteInputReply("not-a-code"))
        assertTrue(controller.isArmed)
        assertTrue(controller.onRemoteInputReply("482913"))
        assertFalse(controller.isArmed)
        val captured = controller.consumeCaptured()!!
        assertEquals(PairingCodeSource.NOTIFICATION_REMOTE_INPUT, captured.source)
        assertArrayEquals("482913".toCharArray(), captured.consume())
    }

    @Test
    fun clipboardDetector_neverReadsWhenDisarmed_andAutoDisarmsOnValidCode() {
        val readCount = AtomicInteger(0)
        var clipValue: CharSequence? = "654321"
        val controller = HyzukuPairingCodeCaptureController(clockMs = { 500L })

        // Disarmed: reader lambda MUST NOT be invoked.
        assertFalse(HyzukuPairingClipboardDetector.detectIfArmed(controller) {
            readCount.incrementAndGet()
            clipValue
        })
        assertEquals(0, readCount.get())

        // Armed with non-pairing clipboard text: stays armed.
        controller.arm(5_000L)
        clipValue = "https://example.com/123456"
        assertFalse(HyzukuPairingClipboardDetector.detectIfArmed(controller) {
            readCount.incrementAndGet()
            clipValue
        })
        assertEquals(1, readCount.get())
        assertTrue(controller.isArmed)

        // Armed with strict 6 digits: captures and auto-disarms.
        clipValue = "654321"
        assertTrue(HyzukuPairingClipboardDetector.detectIfArmed(controller) {
            readCount.incrementAndGet()
            clipValue
        })
        assertEquals(2, readCount.get())
        assertFalse(controller.isArmed)

        // Subsequent check does not read clipboard again.
        assertFalse(HyzukuPairingClipboardDetector.detectIfArmed(controller) {
            readCount.incrementAndGet()
            "111222"
        })
        assertEquals(2, readCount.get())

        val captured = controller.consumeCaptured()!!
        assertEquals(PairingCodeSource.CLIPBOARD, captured.source)
        assertArrayEquals("654321".toCharArray(), captured.consume())
    }
}
