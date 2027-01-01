package com.huayu.agent.platform.browser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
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
        val targetHost = Uri.parse(validatedOrigin).host?.lowercase(Locale.ROOT).orEmpty()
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
                    if (cookie.name.any { it == '\r' || it == '\n' || it == ';' }) {
                        skipped++
                        continue
                    }
                    if (cookie.value.any { it == '\r' || it == '\n' || it == ';' }) {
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
        fun normalizeOrigin(raw: String): String? {
            val trimmed = raw.trim()
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (host.isBlank()) return null
            val port = uri.port
            val portPart = if (port > 0 && !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))) {
                ":$port"
            } else {
                ""
            }
            return "$scheme://$host$portPart"
        }

        fun isDomainAllowed(targetHost: String, cookieDomain: String): Boolean {
            if (targetHost.isBlank()) return false
            val normalizedCookieDomain = cookieDomain.trim().trimStart('.').lowercase(Locale.ROOT)
            if (normalizedCookieDomain.isBlank()) return true
            return targetHost == normalizedCookieDomain || targetHost.endsWith(".$normalizedCookieDomain")
        }

        fun isAllowedNavigationUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed == "about:blank") return true
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            return (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
        }
    }
}
