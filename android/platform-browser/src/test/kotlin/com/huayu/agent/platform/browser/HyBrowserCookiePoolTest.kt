package com.huayu.agent.platform.browser

import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyBrowserCookiePoolTest {

    private class RecordingCookieStoreSink : HyCookieStoreSink {
        val setCookies: MutableList<Pair<String, String>> = mutableListOf()
        var acceptCookieCalls: Int = 0
        var removeSessionCalls: Int = 0
        var flushCalls: Int = 0

        override fun setAcceptCookie(accept: Boolean) {
            acceptCookieCalls++
        }

        override fun setAcceptThirdPartyCookies(webView: WebView, accept: Boolean) = Unit

        override fun setCookie(url: String, value: String) {
            setCookies.add(url to value)
        }

        override fun removeSessionCookies() {
            removeSessionCalls++
        }

        override fun flush() {
            flushCalls++
        }
    }

    @Test
    fun formatHeaderLineStripsMaxAgeAndExpiresEvenWhenExpiryProvided() {
        val futureEpoch = (System.currentTimeMillis() / 1000L) + 86_400L * 365L
        val cookie = HyEphemeralCookie(
            name = "sid",
            value = "ephemeral-secret".toCharArray(),
            domain = ".example.com",
            path = "/app",
            secure = true,
            httpOnly = true,
            expiresEpochSeconds = futureEpoch,
        )
        try {
            val header = cookie.formatHeaderLine()
            val lower = header.lowercase()
            assertFalse("Header must never include Max-Age: $header", lower.contains("max-age"))
            assertFalse("Header must never include Expires: $header", lower.contains("expires"))
            assertTrue(header.startsWith("sid=ephemeral-secret"))
            assertTrue(header.contains("; Path=/app"))
            assertTrue(header.contains("; Domain=.example.com"))
            assertTrue(header.contains("; Secure"))
            assertTrue(header.contains("; HttpOnly"))
        } finally {
            cookie.clear()
        }
    }

    @Test
    fun applySiteCookiesIsSessionOnlyNeverFlushesAndZeroesMemory() {
        val sink = RecordingCookieStoreSink()
        val pool = HyBrowserCookiePool(sink)
        val futureEpoch = (System.currentTimeMillis() / 1000L) + 3_600L

        val secretCookie = HyEphemeralCookie(
            name = "session_id",
            value = "top-secret-token-value".toCharArray(),
            domain = ".example.com",
            path = "/",
            secure = true,
            httpOnly = true,
            expiresEpochSeconds = futureEpoch,
        )
        val injectedDomain = HyEphemeralCookie(
            name = "evil_domain",
            value = "val1".toCharArray(),
            domain = "example.com;Max-Age=999999",
            path = "/",
        )
        val injectedPath = HyEphemeralCookie(
            name = "evil_path",
            value = "val2".toCharArray(),
            domain = "example.com",
            path = "/;Expires=Wed, 09 Jun 2099 10:18:14 GMT",
        )
        val injectedValue = HyEphemeralCookie(
            name = "evil_val",
            value = "ok;Max-Age=999999".toCharArray(),
            domain = "example.com",
            path = "/",
        )
        val injectedName = HyEphemeralCookie(
            name = "evil=Max-Age",
            value = "val3".toCharArray(),
            domain = "example.com",
            path = "/",
        )

        val summary = pool.applySiteCookies(
            origin = "https://app.example.com/login",
            cookies = listOf(secretCookie, injectedDomain, injectedPath, injectedValue, injectedName),
        )

        assertTrue(summary.ok)
        assertEquals("https://app.example.com", summary.origin)
        assertEquals(1, summary.syncedCount)
        assertEquals(4, summary.skippedCount)

        // Zero flush calls during sync.
        assertEquals(0, sink.flushCalls)
        assertEquals(1, sink.setCookies.size)
        val (appliedOrigin, header) = sink.setCookies.single()
        assertEquals("https://app.example.com", appliedOrigin)
        val lowerHeader = header.lowercase()
        assertFalse("Synced cookie must not emit Max-Age: $header", lowerHeader.contains("max-age"))
        assertFalse("Synced cookie must not emit Expires: $header", lowerHeader.contains("expires"))

        // Calling flush() or clearSessionCookies() after syncing must never flush synced cookies to disk.
        pool.flush()
        assertEquals(0, sink.flushCalls)
        pool.clearSessionCookies()
        assertEquals(1, sink.removeSessionCalls)
        assertEquals(0, sink.flushCalls)

        // Every CharArray must be zeroed after applySiteCookies.
        assertTrue(secretCookie.value.all { it == '\u0000' })
        assertTrue(injectedDomain.value.all { it == '\u0000' })
        assertTrue(injectedPath.value.all { it == '\u0000' })
        assertTrue(injectedValue.value.all { it == '\u0000' })
        assertTrue(injectedName.value.all { it == '\u0000' })
    }

    @Test
    fun flushWorksOnlyBeforeAnyCookiesAreSynced() {
        val sink = RecordingCookieStoreSink()
        val pool = HyBrowserCookiePool(sink)
        pool.flush()
        assertEquals(1, sink.flushCalls)

        val cookie = HyEphemeralCookie(
            name = "sid",
            value = "abc".toCharArray(),
            domain = "example.com",
        )
        pool.applySiteCookies("https://example.com", listOf(cookie))
        pool.flush()
        assertEquals(1, sink.flushCalls)
    }
}
