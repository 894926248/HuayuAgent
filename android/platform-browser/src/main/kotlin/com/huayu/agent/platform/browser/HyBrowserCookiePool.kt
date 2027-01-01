package com.huayu.agent.platform.browser

import android.webkit.CookieManager
import android.webkit.WebView
import java.net.URI
import java.util.Locale

/**
 * Ephemeral in-memory cookie entry transferred between Chrome CDP and the built-in WebView pool.
 *
 * Security invariants:
 * - [value] is stored as a [CharArray] and MUST be zeroed immediately via [clear] after injection.
 * - [toString] strictly omits cookie name and value so logs/exceptions can never leak secrets.
 */
class HyEphemeralCookie(
    val name: String,
    val value: CharArray,
    val domain: String,
    val path: String = "/",
    val secure: Boolean = true,
    val httpOnly: Boolean = true,
    val expiresEpochSeconds: Long? = null,
) {
    fun clear() {
        value.fill('\u0000')
    }

    internal fun formatHeaderLine(): String {
        val sb = StringBuilder()
        sb.append(name).append('=').append(value)
        if (path.isNotBlank()) sb.append("; Path=").append(path)
        if (domain.isNotBlank()) sb.append("; Domain=").append(domain)
        if (secure) sb.append("; Secure")
        if (httpOnly) sb.append("; HttpOnly")
        if (expiresEpochSeconds != null && expiresEpochSeconds > 0L) {
            sb.append("; Max-Age=").append(
                (expiresEpochSeconds - (System.currentTimeMillis() / 1000L)).coerceAtLeast(0L),
            )
        }
        return sb.toString()
    }

    override fun toString(): String = "HyEphemeralCookie(domain=$domain, path=$path, secure=$secure, httpOnly=$httpOnly)"
}

/**
 * Non-sensitive cookie transfer summary safe to return to UI / `core-rpc` / model.
 * Deliberately excludes cookie names, values, and raw header strings.
 */
data class CookieSyncSummary(
    val origin: String,
    val syncedCount: Int,
    val skippedCount: Int,
    val ok: Boolean,
    val errorCode: String? = null,
)

/**
 * Target sink receiving in-memory site cookies (implemented by [HyBrowserCookiePool]).
 */
interface HyCookieSyncTarget {
    fun applySiteCookies(origin: String, cookies: List<HyEphemeralCookie>): CookieSyncSummary
}

/**
 * Shared cookie and session pool unifying headed and headless `WebView` instances.
 *
 * Security:
 * - Zero logging of cookie names, values, or headers.
 * - Zero disk export outside Android WebKit's own encrypted profile storage.
 * - Zero exposure to JavaScript bridges or model chat payloads.
 */
class HyBrowserCookiePool(
    private val cookieStoreProvider: () -> CookieManager = { CookieManager.getInstance() },
) : HyCookieSyncTarget {

    fun attach(webView: WebView) {
        val store = cookieStoreProvider()
        store.setAcceptCookie(true)
        store.setAcceptThirdPartyCookies(webView, false)
    }

    fun flush() {
        runCatching { cookieStoreProvider().flush() }
    }

    fun clearSessionCookies() {
        runCatching {
            val store = cookieStoreProvider()
            store.removeSessionCookies(null)
            store.flush()
        }
    }

    override fun applySiteCookies(origin: String, cookies: List<HyEphemeralCookie>): CookieSyncSummary {
        val validatedOrigin = normalizeOrigin(origin)
            ?: return CookieSyncSummary(
                origin = "",
                syncedCount = 0,
                skippedCount = cookies.size,
                ok = false,
                errorCode = "INVALID_ORIGIN",
            )
        val targetHost = extractHost(validatedOrigin)
        var synced = 0
        var skipped = 0
        val store = try {
            cookieStoreProvider()
        } catch (_: Throwable) {
            cookies.forEach(HyEphemeralCookie::clear)
            return CookieSyncSummary(
                origin = validatedOrigin,
                syncedCount = 0,
                skippedCount = cookies.size,
                ok = false,
                errorCode = "COOKIE_STORE_UNAVAILABLE",
            )
        }

        try {
            store.setAcceptCookie(true)
            for (cookie in cookies) {
                try {
                    if (!isDomainAllowed(targetHost, cookie.domain) || cookie.name.isBlank()) {
                        skipped++
                        continue
                    }
                    if (hasHeaderInjectionChars(cookie.name) || hasHeaderInjectionChars(cookie.path)) {
                        skipped++
                        continue
                    }
                    if (cookie.value.any { it == '\r' || it == '\n' || it == ';' || it == '\u0000' }) {
                        skipped++
                        continue
                    }
                    store.setCookie(validatedOrigin, cookie.formatHeaderLine())
                    synced++
                } finally {
                    cookie.clear()
                }
            }
            store.flush()
        } finally {
            cookies.forEach(HyEphemeralCookie::clear)
        }

        return CookieSyncSummary(
            origin = validatedOrigin,
            syncedCount = synced,
            skippedCount = skipped,
            ok = true,
        )
    }

    companion object {
        private fun hasHeaderInjectionChars(raw: String): Boolean =
            raw.any { it == '\r' || it == '\n' || it == ';' || it == '\u0000' }

        private fun parseHttpUri(raw: String): URI? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "https" && scheme != "http") return null
            if (uri.host.isNullOrBlank()) return null
            return uri
        }

        internal fun extractHost(raw: String): String =
            parseHttpUri(raw)?.host?.lowercase(Locale.ROOT).orEmpty()

        fun normalizeOrigin(raw: String): String? {
            val uri = parseHttpUri(raw) ?: return null
            if (!uri.rawUserInfo.isNullOrEmpty()) return null
            val scheme = uri.scheme.lowercase(Locale.ROOT)
            val host = uri.host.lowercase(Locale.ROOT)
            val port = uri.port
            val portPart = if (port > 0 && !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))) {
                ":$port"
            } else {
                ""
            }
            return "$scheme://$host$portPart"
        }

        fun isDomainAllowed(targetHost: String, cookieDomain: String): Boolean {
            val normalizedTarget = targetHost.trim().lowercase(Locale.ROOT)
            if (normalizedTarget.isBlank()) return false
            val rawDomain = cookieDomain.trim()
            if (rawDomain.isEmpty()) return true
            if (rawDomain.any { it.isWhitespace() || it == '/' || it == '\\' || it == ':' || it == '\u0000' }) {
                return false
            }
            val normalizedCookieDomain = rawDomain.trimStart('.').lowercase(Locale.ROOT)
            if (normalizedCookieDomain.isBlank()) return false
            return normalizedTarget == normalizedCookieDomain ||
                normalizedTarget.endsWith(".$normalizedCookieDomain")
        }

        fun isAllowedNavigationUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed == "about:blank") return true
            return parseHttpUri(trimmed) != null
        }
    }
}
