package com.huayu.agent.platform.browser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeBrowserPort(
    override val backendKind: HyBrowserBackendKind,
    var snapshotHandler: suspend (HyBrowserCommand.Snapshot) -> HyBrowserActionResult<HyObservationSnapshot> = {
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    },
    var clickHandler: suspend (HyBrowserCommand.Click) -> HyBrowserActionResult<String> = {
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    },
) : HyBrowserPort {
    override val tabsState: StateFlow<List<HyTabInfo>> = MutableStateFlow(emptyList())
    override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun snapshot(command: HyBrowserCommand.Snapshot) = snapshotHandler(command)
    override suspend fun click(command: HyBrowserCommand.Click) = clickHandler(command)
    override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> =
        HyBrowserActionResult.failure(backendKind, HyBrowserErrors.unavailable("offline"))
    override suspend fun shutdown() = Unit
}

class HyBrowserRouterAndBridgeTest {

    @Test
    fun routerFallsBackAcrossWebViewCdpAndAccessibility() = runTest {
        val webView = FakeBrowserPort(HyBrowserBackendKind.WebView)
        val cdp = FakeBrowserPort(
            HyBrowserBackendKind.ChromeCdp,
            snapshotHandler = {
                HyBrowserActionResult.success(
                    HyBrowserBackendKind.ChromeCdp,
                    HyObservationSnapshot(
                        tabId = "cdp-1",
                        backend = HyBrowserBackendKind.ChromeCdp,
                        mode = HyObservationMode.Interactive,
                        url = "https://example.com",
                        title = "CDP",
                        text = "from-cdp",
                        nodeCount = 1,
                        truncated = false,
                        refs = emptyMap(),
                    ),
                )
            },
        )
        val router = HyBrowserRouter(
            webViewPort = webView,
            cdpPort = cdp,
            accessibilityFallbackSource = { mode, _ ->
                HyBrowserActionResult.success(
                    HyBrowserBackendKind.AccessibilityFallback,
                    HyObservationSnapshot(
                        tabId = "a11y",
                        backend = HyBrowserBackendKind.AccessibilityFallback,
                        mode = mode,
                        url = "app://com.example",
                        title = "A11y",
                        text = "from-a11y",
                        nodeCount = 1,
                        truncated = false,
                        refs = emptyMap(),
                    ),
                )
            },
        )

        val cdpRes = router.snapshot(HyBrowserCommand.Snapshot())
        assertTrue(cdpRes.ok)
        assertEquals(HyBrowserBackendKind.ChromeCdp, cdpRes.backend)
        assertEquals("from-cdp", cdpRes.value?.text)

        cdp.snapshotHandler = {
            HyBrowserActionResult.failure(HyBrowserBackendKind.ChromeCdp, HyBrowserErrors.unavailable("cdp down"))
        }
        val a11yRes = router.snapshot(HyBrowserCommand.Snapshot())
        assertTrue(a11yRes.ok)
        assertEquals(HyBrowserBackendKind.AccessibilityFallback, a11yRes.backend)
        assertEquals("from-a11y", a11yRes.value?.text)
    }

    @Test
    fun routerNeverFallsBackOnNeedsYouAndEmitsEvent() = runTest {
        var cdpCalled = false
        val emitted = mutableListOf<HyNeedsYouEvent>()
        val event = HyNeedsYouEvent(
            tabId = "tab-1",
            url = "https://example.com/challenge",
            title = "Verify",
            reason = HyNeedsYouReason.CaptchaDetected,
            indicator = ".cf-turnstile",
            promotedToHeaded = true,
            detectedAtMs = 1L,
        )
        val webView = FakeBrowserPort(
            HyBrowserBackendKind.WebView,
            clickHandler = {
                HyBrowserActionResult.failure(
                    HyBrowserBackendKind.WebView,
                    HyBrowserErrors.needsYou(HyNeedsYouReason.CaptchaDetected, "CAPTCHA detected"),
                    needsYou = event,
                )
            },
        )
        val cdp = FakeBrowserPort(
            HyBrowserBackendKind.ChromeCdp,
            clickHandler = {
                cdpCalled = true
                HyBrowserActionResult.success(HyBrowserBackendKind.ChromeCdp, "should-not-run")
            },
        )
        val router = HyBrowserRouter(
            webViewPort = webView,
            cdpPort = cdp,
            needsYouCallback = { emitted.add(it) },
        )

        val res = router.click(HyBrowserCommand.Click(ref = "e1"))
        assertFalse(res.ok)
        assertFalse(cdpCalled)
        assertEquals(HyNeedsYouReason.CaptchaDetected, res.needsYou?.reason)
        assertEquals(1, emitted.size)
        assertEquals(HyNeedsYouReason.CaptchaDetected, router.activeNeedsYou.value?.reason)

        router.clearNeedsYou("tab-1")
        assertNull(router.activeNeedsYou.value)
    }

    @Test
    fun refValidatorRejectsStaleAndMalformedRefs() {
        val registry = StableRefRegistry()
        val entry = registry.assign("main", "n7", "button", "OK", protected = false)

        val valid = HyRefValidator.resolve(registry, entry.ref, null, requireTarget = true)
        assertEquals(HyRefValidator.Resolution.Resolved("n7"), valid)

        val stale = HyRefValidator.resolve(registry, "e999", null, requireTarget = true)
        assertTrue(stale is HyRefValidator.Resolution.Invalid)
        assertEquals("NOT_FOUND", (stale as HyRefValidator.Resolution.Invalid).problem.code)

        val malformed = HyRefValidator.resolve(registry, "bad;ref()", null, requireTarget = true)
        assertTrue(malformed is HyRefValidator.Resolution.Invalid)
        assertEquals("INVALID_ARGUMENT", (malformed as HyRefValidator.Resolution.Invalid).problem.code)

        val missing = HyRefValidator.resolve(registry, null, null, requireTarget = true)
        assertTrue(missing is HyRefValidator.Resolution.Invalid)
    }

    @Test
    fun evalJsPolicyBlocksByDefaultAndBlocksSensitiveStorage() {
        assertNotNull(HyEvalJsPolicy.validate("1 + 1", allowEvalJs = false))
        assertNull(HyEvalJsPolicy.validate("document.title", allowEvalJs = true))
        assertNotNull(HyEvalJsPolicy.validate("document.cookie", allowEvalJs = true))
        assertNotNull(HyEvalJsPolicy.validate("window.localStorage.getItem('k')", allowEvalJs = true))
        assertNotNull(HyEvalJsPolicy.validate("sessionStorage.clear()", allowEvalJs = true))
        assertNotNull(HyEvalJsPolicy.validate("HyBrowserBridge.open('t','{}')", allowEvalJs = true))
    }

    @Test
    fun jsBridgeEnforcesTokenAndEvalGateAndParsesCaptchaReason() = runTest {
        val token = HyBrowserJsBridge.generateToken()
        var reportedReason: HyNeedsYouReason? = null
        val bridge = HyBrowserJsBridge(
            tabId = "tab-1",
            bridgeToken = token,
            portProvider = { FakeBrowserPort(HyBrowserBackendKind.WebView) },
            dispatchScope = this,
            onNeedsYouDetected = { _, _, _, reason, _ -> reportedReason = reason },
        )

        val wrong = JSONObject(bridge.click("wrong-token", """{"ref":"e1"}"""))
        assertFalse(wrong.getBoolean("ok"))
        assertEquals("PERMISSION_DENIED", wrong.getString("code"))

        val evalDenied = JSONObject(bridge.eval_js(token, """{"script":"1+1"}"""))
        assertFalse(evalDenied.getBoolean("ok"))
        assertEquals("PERMISSION_DENIED", evalDenied.getString("code"))

        assertTrue(
            bridge.reportNeedsYou(
                token,
                """{"url":"https://example.com","title":"Check","reason":"captcha_detected","indicator":".cf-turnstile"}""",
            ),
        )
        assertEquals(HyNeedsYouReason.CaptchaDetected, reportedReason)
    }

    @Test
    fun cookiePoolValidatesUrlsAndOriginsWithoutAndroidUriStub() {
        assertEquals("https://example.com", HyBrowserCookiePool.normalizeOrigin("https://Example.COM:443/path"))
        assertEquals("http://example.com:8080", HyBrowserCookiePool.normalizeOrigin("http://example.com:8080/x"))
        assertNull(HyBrowserCookiePool.normalizeOrigin("https://user:pass@example.com"))
        assertNull(HyBrowserCookiePool.normalizeOrigin("javascript:alert(1)"))

        assertTrue(HyBrowserCookiePool.isAllowedNavigationUrl("about:blank"))
        assertTrue(HyBrowserCookiePool.isAllowedNavigationUrl("https://example.com/a"))
        assertFalse(HyBrowserCookiePool.isAllowedNavigationUrl("file:///etc/passwd"))
        assertFalse(HyBrowserCookiePool.isAllowedNavigationUrl("javascript:alert(1)"))
        assertFalse(HyBrowserCookiePool.isAllowedNavigationUrl("data:text/html,<h1>hi</h1>"))

        assertTrue(HyBrowserCookiePool.isDomainAllowed("app.example.com", ".example.com"))
        assertFalse(HyBrowserCookiePool.isDomainAllowed("evil-example.com", "example.com"))
        assertFalse(HyBrowserCookiePool.isDomainAllowed("example.com", "sub.example.com"))
        assertFalse(HyBrowserCookiePool.isDomainAllowed("example.com", "."))
    }
}
