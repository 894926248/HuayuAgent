package com.huayu.agent.platform.browser

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyCdpBridgeAdapterTest {

    @Test
    fun jsonRpcBuildersProduceValidCdpFrames() {
        val nav = JSONObject(HyCdpJsonRpc.buildPageNavigate(1L, "https://example.com/app"))
        assertEquals(1L, nav.getLong("id"))
        assertEquals("Page.navigate", nav.getString("method"))
        assertEquals("https://example.com/app", nav.getJSONObject("params").getString("url"))

        val eval = JSONObject(HyCdpJsonRpc.buildRuntimeEvaluate(2L, "document.title", returnByValue = true))
        assertEquals(2L, eval.getLong("id"))
        assertEquals("Runtime.evaluate", eval.getString("method"))
        assertEquals("document.title", eval.getJSONObject("params").getString("expression"))
        assertTrue(eval.getJSONObject("params").getBoolean("returnByValue"))

        val cookies = JSONObject(HyCdpJsonRpc.buildGetCookies(3L, listOf("https://example.com")))
        assertEquals(3L, cookies.getLong("id"))
        assertEquals("Network.getCookies", cookies.getString("method"))
        assertEquals("https://example.com", cookies.getJSONObject("params").getJSONArray("urls").getString(0))

        val targets = JSONObject(HyCdpJsonRpc.buildGetTargets(4L))
        assertEquals(4L, targets.getLong("id"))
        assertEquals("Target.getTargets", targets.getString("method"))
    }

    @Test
    fun parseTargetsFiltersPagesAndRedactsWsUrlInToString() {
        val raw = JSONObject()
            .put("id", 4)
            .put(
                "result",
                JSONObject().put(
                    "targetInfos",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("targetId", "page-1")
                                .put("type", "page")
                                .put("title", "Dashboard")
                                .put("url", "https://example.com/dash")
                                .put("webSocketDebuggerUrl", "ws://127.0.0.1:9222/devtools/page/secret-token-xyz"),
                        )
                        .put(
                            JSONObject()
                                .put("targetId", "sw-1")
                                .put("type", "service_worker")
                                .put("title", "SW")
                                .put("url", "https://example.com/sw.js"),
                        ),
                ),
            )
            .toString()

        val targets = HyCdpJsonRpc.parseTargetsResponse(raw, pagesOnly = true)
        assertEquals(1, targets.size)
        assertEquals("page-1", targets[0].id)
        assertFalse(targets[0].toString().contains("secret-token-xyz"))
    }

    @Test
    fun cookieParsingStrictlyFiltersDomainRejectsInjectionAndRedactsToString() {
        val secretSid = "SID_ULTRA_SECRET_999"
        val foreignSecret = "EVIL_COOKIE_888"
        val raw = JSONObject()
            .put("id", 10)
            .put(
                "result",
                JSONObject().put(
                    "cookies",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("name", "sid")
                                .put("value", secretSid)
                                .put("domain", ".example.com")
                                .put("path", "/")
                                .put("secure", true)
                                .put("httpOnly", true),
                        )
                        .put(
                            JSONObject()
                                .put("name", "host_only")
                                .put("value", "ok-value")
                                .put("domain", "")
                                .put("path", "/"),
                        )
                        .put(
                            JSONObject()
                                .put("name", "other")
                                .put("value", foreignSecret)
                                .put("domain", "evil-example.com")
                                .put("path", "/"),
                        )
                        .put(
                            JSONObject()
                                .put("name", "bad_sub")
                                .put("value", foreignSecret)
                                .put("domain", "sub.example.com")
                                .put("path", "/"),
                        )
                        .put(
                            JSONObject()
                                .put("name", "inject\r\nname")
                                .put("value", "boom")
                                .put("domain", "example.com")
                                .put("path", "/"),
                        )
                        .put(
                            JSONObject()
                                .put("name", "dot_domain")
                                .put("value", "nope")
                                .put("domain", ".")
                                .put("path", "/"),
                        ),
                ),
            )
            .toString()

        val parsed = HyCdpJsonRpc.parseAndFilterCookies(raw, "https://example.com/login")
        assertEquals(2, parsed.cookies.size)
        assertEquals(4, parsed.skippedCount)

        assertFalse(parsed.toString().contains(secretSid))
        assertFalse(parsed.toString().contains(foreignSecret))
        assertFalse(parsed.cookies[0].toString().contains(secretSid))
        assertFalse(parsed.cookies[0].toString().contains("sid"))

        val rpcResponse = HyCdpJsonRpc.parseResponse(raw)
        assertFalse(rpcResponse.toString().contains(secretSid))
        assertFalse(rpcResponse.toString().contains(foreignSecret))

        parsed.clearAll()
        assertTrue(parsed.cookies[0].value.all { it == '\u0000' })
    }

    @Test
    fun syncSiteCookiesZeroesMemoryAndReturnsCountsOnly() = runTest {
        val secretValue = "SUPER_SECRET_SESSION_TOKEN"
        val received = mutableListOf<HyEphemeralCookie>()
        val target = object : HyCookieSyncTarget {
            override fun applySiteCookies(origin: String, cookies: List<HyEphemeralCookie>): CookieSyncSummary {
                received.addAll(cookies)
                assertEquals(1, cookies.size)
                assertEquals(secretValue, String(cookies[0].value))
                return CookieSyncSummary(origin = origin, syncedCount = cookies.size, skippedCount = 0, ok = true)
            }
        }
        val forwarder = object : HyzukuLocalSocketForwarder {
            override suspend fun forwardToLoopback(abstractSocketName: String): Int = 9222
            override suspend fun closeForward(localPort: Int) = Unit
        }
        val transport = object : CdpSessionTransport {
            override suspend fun listTargets(localPort: Int): List<HyCdpTarget> = listOf(
                HyCdpTarget("t1", "Site", "https://app.example.com", "page", null),
            )
            override suspend fun sendCommand(targetId: String, method: String, paramsJson: String): String {
                assertEquals("Network.getCookies", method)
                return JSONObject()
                    .put("id", 1)
                    .put(
                        "result",
                        JSONObject().put(
                            "cookies",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("name", "auth")
                                        .put("value", secretValue)
                                        .put("domain", "example.com")
                                        .put("path", "/"),
                                )
                                .put(
                                    JSONObject()
                                        .put("name", "tracker")
                                        .put("value", "TRACK_VAL")
                                        .put("domain", "tracker.other.com")
                                        .put("path", "/"),
                                ),
                        ),
                    )
                    .toString()
            }
            override suspend fun close() = Unit
        }

        val adapter = HyCdpBridgeAdapter(forwarder, transport, target)
        val summary = adapter.syncSiteCookies("https://app.example.com")
        assertTrue(summary.ok)
        assertEquals(1, summary.syncedCount)
        assertEquals(1, summary.skippedCount)
        assertFalse(summary.toString().contains(secretValue))
        assertFalse(adapter.toString().contains(secretValue))
        assertTrue(received[0].value.all { it == '\u0000' })
    }

    @Test
    fun evalJsAndErrorRedactionProtectSecrets() = runTest {
        val forwarder = object : HyzukuLocalSocketForwarder {
            override suspend fun forwardToLoopback(abstractSocketName: String): Int = 9222
            override suspend fun closeForward(localPort: Int) = Unit
        }
        val transport = object : CdpSessionTransport {
            override suspend fun listTargets(localPort: Int): List<HyCdpTarget> = listOf(
                HyCdpTarget("t1", "Page", "https://example.com", "page", null),
            )
            override suspend fun sendCommand(targetId: String, method: String, paramsJson: String): String =
                JSONObject()
                    .put("id", 2)
                    .put("error", JSONObject().put("code", -32000).put("message", "cookie=abc123secret failed"))
                    .toString()
            override suspend fun close() = Unit
        }

        val defaultAdapter = HyCdpBridgeAdapter(forwarder, transport, object : HyCookieSyncTarget {
            override fun applySiteCookies(origin: String, cookies: List<HyEphemeralCookie>) =
                CookieSyncSummary(origin, 0, 0, true)
        })
        val denied = defaultAdapter.evalJs(HyBrowserCommand.EvalJs(script = "1+1"))
        assertFalse(denied.ok)
        assertEquals("PERMISSION_DENIED", denied.problem?.code)

        val enabledAdapter = HyCdpBridgeAdapter(
            forwarder,
            transport,
            object : HyCookieSyncTarget {
                override fun applySiteCookies(origin: String, cookies: List<HyEphemeralCookie>) =
                    CookieSyncSummary(origin, 0, 0, true)
            },
            allowEvalJs = true,
        )
        val blockedCookieRead = enabledAdapter.evalJs(HyBrowserCommand.EvalJs(script = "document.cookie"))
        assertFalse(blockedCookieRead.ok)
        assertEquals("PERMISSION_DENIED", blockedCookieRead.problem?.code)

        val errored = enabledAdapter.evalJs(HyBrowserCommand.EvalJs(script = "1+1"))
        assertFalse(errored.ok)
        val problem = errored.problem
        assertNotNull(problem)
        assertFalse(problem!!.detail.contains("abc123secret"))
        assertTrue(problem.detail.contains("[REDACTED]"))

        val typeCmd = HyBrowserCommand.Type(ref = "e1", text = "my-secret-password")
        assertFalse(typeCmd.toString().contains("my-secret-password"))
        val evalCmd = HyBrowserCommand.EvalJs(script = "secretScript()")
        assertFalse(evalCmd.toString().contains("secretScript"))
        assertNull(HyCdpJsonRpc.parseNavigateResponse("""{"id":1,"result":{"frameId":"f1"}}""").errorText)
    }
}
