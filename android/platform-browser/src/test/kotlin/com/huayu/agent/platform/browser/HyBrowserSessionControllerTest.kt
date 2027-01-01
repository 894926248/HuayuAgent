package com.huayu.agent.platform.browser

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyBrowserSessionControllerTest {

    @Test
    fun exposesAllSessionOperationsAndRedactsThrownErrors() = runTest {
        val shutdownCalls = AtomicInteger(0)
        val port = RecordingBrowserPort(
            onShutdown = { shutdownCalls.incrementAndGet() },
        )
        val controller = HyBrowserSessionController(
            webViewPort = port,
        )

        val opened = controller.open("https://example.com")
        assertTrue(opened.ok)
        assertEquals("tab-1", opened.value?.tabId)

        val tabList = controller.tabs()
        assertTrue(tabList.ok)
        assertEquals(1, tabList.value?.size)

        val snap = controller.snapshot(mode = HyObservationMode.Interactive)
        assertTrue(snap.ok)
        assertEquals("page text", snap.value?.text)

        assertTrue(controller.click(ref = "e1").ok)
        assertTrue(controller.type(text = "super-secret-password", ref = "e2").ok)
        assertTrue(controller.scroll(direction = HyScrollDirection.Down, amountPx = 400).ok)
        assertTrue(controller.waitFor(HyWaitCondition(selector = "#ready")).ok)

        val article = controller.extractArticle()
        assertTrue(article.ok)
        assertEquals("Article body", article.value?.content)

        // Ensure thrown error containing cookie/token is strictly redacted.
        port.clickOverride = {
            throw IllegalStateException("boom cookie=session_secret_value token=abc123")
        }
        val failedClick = controller.click(ref = "e1")
        assertFalse(failedClick.ok)
        assertEquals("INTERNAL_ERROR", failedClick.problem?.code)
        assertFalse(failedClick.problem?.detail.orEmpty().contains("session_secret_value"))
        assertFalse(failedClick.problem?.detail.orEmpty().contains("abc123"))

        // Idempotent shutdown.
        controller.shutdown()
        controller.shutdown()
        assertTrue(controller.isClosed)
        assertEquals(1, shutdownCalls.get())

        val afterClose = controller.open("https://example.com")
        assertFalse(afterClose.ok)
        assertEquals("BRIDGE_UNAVAILABLE", afterClose.problem?.code)

        val rpcAfterClose = JSONObject(controller.dispatchRpcJson("browser.tabs", "{}"))
        assertFalse(rpcAfterClose.getBoolean("ok"))
        assertEquals("BRIDGE_UNAVAILABLE", rpcAfterClose.getJSONObject("problem").getString("code"))
    }

    @Test
    fun syncSiteCookiesValidatesOriginRunsInMemoryAndRedactsFailures() = runTest {
        val syncCalls = AtomicInteger(0)
        val controllerWithoutCdp = HyBrowserSessionController(
            webViewPort = RecordingBrowserPort(),
        )

        val invalidOrigin = controllerWithoutCdp.syncSiteCookies("javascript:alert(1)")
        assertFalse(invalidOrigin.ok)
        assertEquals(HyBrowserSessionController.ERR_INVALID_ORIGIN, invalidOrigin.errorCode)

        val missingCdp = controllerWithoutCdp.syncSiteCookies("https://Example.COM/path")
        assertFalse(missingCdp.ok)
        assertEquals("https://example.com", missingCdp.origin)
        assertEquals(HyBrowserSessionController.ERR_CDP_UNAVAILABLE, missingCdp.errorCode)

        val controllerWithCdp = HyBrowserSessionController(
            webViewPort = RecordingBrowserPort(),
            cookieSyncHandler = { origin, _ ->
                syncCalls.incrementAndGet()
                CookieSyncSummary(origin = origin, syncedCount = 3, skippedCount = 1, ok = true)
            },
        )
        val synced = controllerWithCdp.syncSiteCookies("https://Example.COM:443/login")
        assertTrue(synced.ok)
        assertEquals("https://example.com", synced.origin)
        assertEquals(3, synced.syncedCount)
        assertEquals(1, synced.skippedCount)
        assertEquals(1, syncCalls.get())

        val failingSyncController = HyBrowserSessionController(
            webViewPort = RecordingBrowserPort(),
            cookieSyncHandler = { _, _ ->
                throw RuntimeException("Set-Cookie: sid=super_secret_cookie_val")
            },
        )
        val failed = failingSyncController.syncSiteCookies("https://example.com")
        assertFalse(failed.ok)
        assertEquals(HyBrowserSessionController.ERR_COOKIE_SYNC_FAILED, failed.errorCode)
        assertFalse(failed.toString().contains("super_secret_cookie_val"))

        failingSyncController.shutdown()
        val closedSync = failingSyncController.syncSiteCookies("https://example.com")
        assertFalse(closedSync.ok)
        assertEquals(HyBrowserSessionController.ERR_SESSION_CLOSED, closedSync.errorCode)
    }

    @Test
    fun emitsDeduplicatedNeedsYouCallbacksAndSupportsClear() = runTest {
        val observedReasons = mutableListOf<HyNeedsYouReason>()
        val event = HyNeedsYouEvent(
            tabId = "tab-1",
            url = "https://example.com/verify",
            title = "Check",
            reason = HyNeedsYouReason.TwoFactorRequired,
            indicator = "otp-input",
            promotedToHeaded = true,
            detectedAtMs = 42_000L,
        )
        val port = RecordingBrowserPort(
            snapshotOverride = {
                HyBrowserActionResult.success(
                    HyBrowserBackendKind.WebView,
                    HyObservationSnapshot(
                        tabId = "tab-1",
                        backend = HyBrowserBackendKind.WebView,
                        mode = HyObservationMode.Interactive,
                        url = event.url,
                        title = event.title,
                        text = "Enter 2FA code",
                        nodeCount = 1,
                        truncated = false,
                        refs = emptyMap(),
                        needsYouReason = HyNeedsYouReason.TwoFactorRequired,
                        needsYouIndicator = event.indicator,
                    ),
                )
            },
            clickOverride = {
                HyBrowserActionResult.failure(
                    HyBrowserBackendKind.WebView,
                    HyBrowserErrors.needsYou(HyNeedsYouReason.TwoFactorRequired, "2FA required"),
                    needsYou = event,
                )
            },
        )
        val controller = HyBrowserSessionController(
            webViewPort = port,
            needsYouCallback = { observedReasons.add(it.reason) },
        )

        val throwingListener = HyBrowserNeedsYouCallback { error("listener bug") }
        controller.addNeedsYouCallback(throwingListener)

        val clickRes = controller.click(ref = "e1")
        assertFalse(clickRes.ok)
        assertEquals(HyNeedsYouReason.TwoFactorRequired, controller.lastNeedsYouReason.value)
        assertEquals(listOf(HyNeedsYouReason.TwoFactorRequired), observedReasons)

        // Duplicate event with same (tabId, reason, detectedAtMs) is suppressed.
        controller.click(ref = "e1")
        assertEquals(1, observedReasons.size)

        controller.removeNeedsYouCallback(throwingListener)
        controller.clearNeedsYou("tab-1")
        assertNull(controller.lastNeedsYouReason.value)
        assertNull(controller.activeNeedsYou.value)

        // Subsequent snapshot detection triggers callback cleanly after clear.
        assertTrue(controller.snapshot().ok)
        assertEquals(HyNeedsYouReason.TwoFactorRequired, controller.lastNeedsYouReason.value)
        assertEquals(2, observedReasons.size)
    }

    @Test
    fun serializesConcurrentOperationsThroughSessionMutex() = runTest {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val port = RecordingBrowserPort(
            clickOverride = {
                val active = inFlight.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, active) }
                delay(15)
                inFlight.decrementAndGet()
                HyBrowserActionResult.success(HyBrowserBackendKind.WebView, "ok")
            },
        )
        val controller = HyBrowserSessionController(webViewPort = port)

        val results = (1..5).map { idx ->
            async { controller.click(ref = "e$idx") }
        }.awaitAll()

        assertTrue(results.all { it.ok })
        assertEquals(1, maxConcurrent.get())
    }

    private class RecordingBrowserPort(
        var clickOverride: (suspend (HyBrowserCommand.Click) -> HyBrowserActionResult<String>)? = null,
        var snapshotOverride: (suspend (HyBrowserCommand.Snapshot) -> HyBrowserActionResult<HyObservationSnapshot>)? = null,
        private val onShutdown: () -> Unit = {},
    ) : HyBrowserPort {
        override val backendKind: HyBrowserBackendKind = HyBrowserBackendKind.WebView
        private val _tabsState = MutableStateFlow<List<HyTabInfo>>(emptyList())
        override val tabsState: StateFlow<List<HyTabInfo>> = _tabsState

        override suspend fun open(command: HyBrowserCommand.Open): HyBrowserActionResult<HyTabInfo> {
            val info = HyTabInfo(
                tabId = command.tabId ?: "tab-1",
                title = "Example",
                url = command.url,
                mode = command.mode,
                backend = backendKind,
                isActive = true,
                isLoading = false,
                canGoBack = false,
                canGoForward = false,
            )
            _tabsState.value = listOf(info)
            return HyBrowserActionResult.success(backendKind, info)
        }

        override suspend fun tabs(command: HyBrowserCommand.Tabs): HyBrowserActionResult<List<HyTabInfo>> =
            HyBrowserActionResult.success(backendKind, _tabsState.value)

        override suspend fun snapshot(command: HyBrowserCommand.Snapshot): HyBrowserActionResult<HyObservationSnapshot> =
            snapshotOverride?.invoke(command) ?: HyBrowserActionResult.success(
                backendKind,
                HyObservationSnapshot(
                    tabId = command.tabId ?: "tab-1",
                    backend = backendKind,
                    mode = command.mode,
                    url = "https://example.com",
                    title = "Example",
                    text = "page text",
                    nodeCount = 1,
                    truncated = false,
                    refs = emptyMap(),
                ),
            )

        override suspend fun click(command: HyBrowserCommand.Click): HyBrowserActionResult<String> =
            clickOverride?.invoke(command) ?: HyBrowserActionResult.success(backendKind, "clicked")

        override suspend fun type(command: HyBrowserCommand.Type): HyBrowserActionResult<String> =
            HyBrowserActionResult.success(backendKind, "typed")

        override suspend fun press(command: HyBrowserCommand.Press): HyBrowserActionResult<String> =
            HyBrowserActionResult.success(backendKind, "pressed")

        override suspend fun select(command: HyBrowserCommand.Select): HyBrowserActionResult<String> =
            HyBrowserActionResult.success(backendKind, "selected")

        override suspend fun scroll(command: HyBrowserCommand.Scroll): HyBrowserActionResult<String> =
            HyBrowserActionResult.success(backendKind, "scrolled")

        override suspend fun waitFor(command: HyBrowserCommand.WaitFor): HyBrowserActionResult<String> =
            HyBrowserActionResult.success(backendKind, "matched")

        override suspend fun evalJs(command: HyBrowserCommand.EvalJs): HyBrowserActionResult<String> =
            HyBrowserActionResult.failure(backendKind, HyBrowserErrors.permissionDenied("disabled"))

        override suspend fun screenshot(command: HyBrowserCommand.Screenshot): HyBrowserActionResult<HyScreenshotResult> =
            HyBrowserActionResult.success(
                backendKind,
                HyScreenshotResult("tab-1", 10, 10, pngBytes = byteArrayOf(1, 2, 3)),
            )

        override suspend fun extractArticle(command: HyBrowserCommand.ExtractArticle): HyBrowserActionResult<HyArticleSnapshot> =
            HyBrowserActionResult.success(
                backendKind,
                HyArticleSnapshot(
                    tabId = command.tabId ?: "tab-1",
                    url = "https://example.com",
                    title = "Article",
                    byline = "Author",
                    content = "Article body",
                    charCount = 12,
                    truncated = false,
                ),
            )

        override suspend fun shutdown() {
            _tabsState.value = emptyList()
            onShutdown()
        }
    }
}
