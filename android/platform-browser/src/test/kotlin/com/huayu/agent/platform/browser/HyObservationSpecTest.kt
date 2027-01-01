package com.huayu.agent.platform.browser

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyObservationSpecTest {

    @Test
    fun roleAliasCoversInteractiveRoles() {
        for (role in HyObservationSpec.INTERACTIVE_ROLES) {
            assertTrue("Missing ROLE_ALIAS for $role", HyObservationSpec.ROLE_ALIAS.containsKey(role))
        }
        assertEquals("btn", HyObservationSpec.aliasFor("button"))
        assertEquals("inp", HyObservationSpec.aliasFor("textbox"))
        assertEquals("lnk", HyObservationSpec.aliasFor("link"))
        assertEquals("sel", HyObservationSpec.aliasFor("combobox"))
    }

    @Test
    fun protectedFieldsAreMaskedAcrossAllRenderModes() {
        val secret = "SuperSecret!Pass123"
        val otpSecret = "849201"
        val trees = listOf(
            HyAxTree(
                frame = HyAxFrame(frameId = "main", url = "https://example.com/login"),
                nodes = listOf(
                    HyAxNode(
                        nodeId = "root",
                        role = "RootWebArea",
                        name = "Sign in",
                        childIds = listOf("user", "pwd", "otp", "cc", "btn"),
                    ),
                    HyAxNode(
                        nodeId = "user",
                        backendNodeId = "n1",
                        role = "textbox",
                        name = "Email",
                        value = "alice@example.com",
                    ),
                    HyAxNode(
                        nodeId = "pwd",
                        backendNodeId = "n2",
                        role = "textbox",
                        name = "Password",
                        value = secret,
                        properties = listOf(
                            HyAxProperty("protected", true),
                            HyAxProperty("value", secret),
                        ),
                        childIds = listOf("pwd-leak"),
                    ),
                    HyAxNode(
                        nodeId = "pwd-leak",
                        role = "StaticText",
                        name = secret,
                    ),
                    HyAxNode(
                        nodeId = "otp",
                        backendNodeId = "n3",
                        role = "textbox",
                        name = "Verification code",
                        value = otpSecret,
                        properties = listOf(
                            HyAxProperty("autocomplete", "one-time-code"),
                        ),
                    ),
                    HyAxNode(
                        nodeId = "cc",
                        backendNodeId = "n4",
                        role = "textbox",
                        name = "Card",
                        value = "4111111111111111",
                        properties = listOf(
                            HyAxProperty("autocomplete", "cc-number"),
                        ),
                    ),
                    HyAxNode(
                        nodeId = "btn",
                        backendNodeId = "n5",
                        role = "button",
                        name = "Continue",
                    ),
                ),
            ),
        )

        val refs = StableRefRegistry()
        val interactive = HyObservationRenderer.render(trees, refs, HyObservationMode.Interactive)
        assertFalse(interactive.text.contains(secret))
        assertFalse(interactive.text.contains(otpSecret))
        assertFalse(interactive.text.contains("4111111111111111"))
        assertTrue(interactive.text.contains("val=[REDACTED]"))
        assertTrue(interactive.text.contains("alice@example.com"))
        assertTrue(interactive.refs.values.first { it.name == "Password" }.protected)
        assertTrue(interactive.refs.values.first { it.name == "Verification code" }.protected)
        assertTrue(interactive.refs.values.first { it.name == "Card" }.protected)

        val readable = HyObservationRenderer.render(trees, refs, HyObservationMode.Readable)
        assertFalse(readable.text.contains(secret))
        assertFalse(readable.text.contains(otpSecret))

        val full = HyObservationRenderer.render(trees, refs, HyObservationMode.Full)
        assertFalse(full.text.contains(secret))
        assertFalse(full.text.contains(otpSecret))
        assertTrue(full.text.contains("password val=[REDACTED]"))
    }

    @Test
    fun stableRefsStayConsistentAcrossRepeatedObservations() {
        val tree = HyAxTree(
            frame = HyAxFrame("main", "https://example.com"),
            nodes = listOf(
                HyAxNode("root", role = "RootWebArea", name = "Home", childIds = listOf("a", "b")),
                HyAxNode("a", backendNodeId = "n10", role = "button", name = "Save"),
                HyAxNode("b", backendNodeId = "n20", role = "link", name = "Docs"),
            ),
        )
        val registry = StableRefRegistry()
        val first = HyObservationRenderer.render(listOf(tree), registry, HyObservationMode.Interactive)
        val saveRefFirst = first.refs.entries.first { it.value.name == "Save" }.key

        val reordered = HyAxTree(
            frame = HyAxFrame("main", "https://example.com"),
            nodes = listOf(
                HyAxNode("root", role = "RootWebArea", name = "Home", childIds = listOf("b", "a")),
                HyAxNode("b", backendNodeId = "n20", role = "link", name = "Docs"),
                HyAxNode("a", backendNodeId = "n10", role = "button", name = "Save Again"),
            ),
        )
        val second = HyObservationRenderer.render(listOf(reordered), registry, HyObservationMode.Interactive)
        val saveRefSecond = second.refs.entries.first { it.value.name == "Save Again" }.key
        assertEquals(saveRefFirst, saveRefSecond)
    }

    @Test
    fun interactiveBudgetEnforcesMaxNodesAndMaxCharsWithOverflowMarker() {
        val children = (1..80).map { "b$it" }
        val nodes = buildList {
            add(HyAxNode("root", role = "RootWebArea", name = "Catalog", childIds = children))
            for (i in 1..80) {
                add(
                    HyAxNode(
                        nodeId = "b$i",
                        backendNodeId = "n$i",
                        role = "button",
                        name = "Action Button Number $i With Extra Descriptive Label",
                    ),
                )
            }
        }
        val tree = listOf(HyAxTree(HyAxFrame("main", "https://example.com/catalog"), nodes))
        val refs = StableRefRegistry()

        val nodeBudget = HyObservationBudget(maxNodes = 12, maxChars = 24_000)
        val byNodes = HyObservationRenderer.render(tree, refs, HyObservationMode.Interactive, nodeBudget)
        assertTrue(byNodes.truncated)
        assertEquals(12, byNodes.nodeCount)
        assertTrue(byNodes.text.contains("truncated"))

        val charBudget = HyObservationBudget(maxNodes = 150, maxChars = 500)
        val byChars = HyObservationRenderer.render(tree, refs, HyObservationMode.Interactive, charBudget)
        assertTrue(byChars.truncated)
        assertTrue("Expected <= 500 chars, got ${byChars.text.length}", byChars.text.length <= 500)
        assertTrue(byChars.text.contains("truncated"))
    }

    @Test
    fun readableAndFullBudgetsStrictlyCapLengthIncludingOverflowMarker() {
        val longText = "Lorem ipsum dolor sit amet consectetur adipiscing elit. ".repeat(4)
        val paragraphIds = (1..15).map { "p$it" }
        val nodes = buildList {
            add(HyAxNode("root", role = "RootWebArea", name = "Long Article", childIds = paragraphIds))
            for (id in paragraphIds) {
                add(HyAxNode(id, role = "StaticText", name = "$id $longText"))
            }
        }
        val tree = listOf(HyAxTree(HyAxFrame("main", "https://example.com/article"), nodes))
        val refs = StableRefRegistry()

        val readable = HyObservationRenderer.render(
            tree,
            refs,
            HyObservationMode.Readable,
            HyObservationBudget(maxChars = 500),
        )
        assertTrue(readable.truncated)
        assertTrue("Readable length=${readable.text.length}", readable.text.length <= 500)
        assertTrue(readable.text.contains("[readable text truncated]"))

        val full = HyObservationRenderer.render(
            tree,
            refs,
            HyObservationMode.Full,
            HyObservationBudget(maxNodes = 200, maxChars = 1000),
        )
        assertTrue(full.truncated)
        assertTrue("Full length=${full.text.length}", full.text.length <= 1000)
        assertTrue(full.text.contains("[observation truncated]"))
    }

    @Test
    fun challengeDetectorFlagsCaptchaTwoFactorAndLoginWithPriority() {
        val captchaTrees = listOf(
            HyAxTree(
                frame = HyAxFrame("iframe-1", "https://challenges.cloudflare.com/cdn-cgi/challenge"),
                nodes = listOf(
                    HyAxNode("root", role = "RootWebArea", name = "Just a moment..."),
                ),
            ),
        )
        val captcha = HyChallengeDetector.detect(captchaTrees, url = "https://example.com")
        assertNotNull(captcha)
        assertEquals(HyNeedsYouReason.CaptchaDetected, captcha!!.primaryReason)
        assertTrue(HyNeedsYouReason.CaptchaDetected in captcha.flags)

        val twoFaTrees = listOf(
            HyAxTree(
                frame = HyAxFrame("main", "https://example.com/2fa"),
                nodes = listOf(
                    HyAxNode("root", role = "RootWebArea", name = "Verify"),
                    HyAxNode(
                        nodeId = "otp",
                        role = "textbox",
                        name = "6-digit code",
                        properties = listOf(HyAxProperty("autocomplete", "one-time-code")),
                    ),
                ),
            ),
        )
        val twoFa = HyChallengeDetector.detect(twoFaTrees, url = "https://example.com/2fa")
        assertNotNull(twoFa)
        assertEquals(HyNeedsYouReason.TwoFactorRequired, twoFa!!.primaryReason)

        val loginTrees = listOf(
            HyAxTree(
                frame = HyAxFrame("main", "https://example.com/login"),
                nodes = listOf(
                    HyAxNode("root", role = "RootWebArea", name = "Login"),
                    HyAxNode(
                        nodeId = "pw",
                        role = "textbox",
                        name = "Password",
                        properties = listOf(HyAxProperty("protected", true)),
                    ),
                ),
            ),
        )
        val login = HyChallengeDetector.detect(loginTrees, url = "https://example.com/login")
        assertNotNull(login)
        assertEquals(HyNeedsYouReason.LoginRequired, login!!.primaryReason)

        val normalTrees = listOf(
            HyAxTree(
                frame = HyAxFrame("main", "https://example.com/docs"),
                nodes = listOf(
                    HyAxNode("root", role = "RootWebArea", name = "Docs"),
                    HyAxNode("b1", backendNodeId = "n1", role = "button", name = "Read more"),
                ),
            ),
        )
        assertNull(HyChallengeDetector.detect(normalTrees, url = "https://example.com/docs", title = "Docs"))
    }

    @Test
    fun parseTreesJsonHandlesCdpEnvelopeAndScriptIncludesIframeGuard() {
        val raw = JSONArray().put(
            JSONObject()
                .put("frame", JSONObject().put("frameId", "main").put("url", "https://example.com"))
                .put(
                    "tree",
                    JSONObject().put(
                        "nodes",
                        JSONArray().put(
                            JSONObject()
                                .put("nodeId", "n1")
                                .put("backendDOMNodeId", "n1")
                                .put("role", JSONObject().put("value", "button"))
                                .put("name", JSONObject().put("value", "Submit")),
                        ),
                    ),
                ),
        )
        val parsed = HyObservationSpec.parseTreesJson(raw)
        assertEquals(1, parsed.size)
        assertEquals("button", parsed[0].nodes[0].role)
        assertEquals("Submit", parsed[0].nodes[0].name)

        val script = HyObservationScript.bootstrapScript("test-token-123")
        assertTrue(script.contains("ROLE_ALIAS"))
        assertTrue(script.contains("contentDocument"))
        assertTrue(script.contains("crossOrigin"))
        assertTrue(script.contains("captcha_detected"))
        assertFalse(script.contains("document.cookie"))
        assertTrue(script.contains("isProtectedSubtree"))
        assertTrue(script.contains("safeText"))
        assertTrue(script.contains("[data-hy-protected=\"true\"]"))
        assertTrue(script.contains("!isProt && (isInter"))
    }

    @Test
    fun sanitizeTreesScrubsProtectedNameMatchingValueAndSuppressesBannerLeaks() {
        val leakedSecret = "SecretPass!42"
        val dialogSecret = "DialogHiddenToken!99"
        val trees = listOf(
            HyAxTree(
                frame = HyAxFrame(frameId = "main", url = "https://example.com/secure"),
                nodes = listOf(
                    HyAxNode("root", role = "RootWebArea", name = "Vault", childIds = listOf("pw", "dlg")),
                    HyAxNode(
                        nodeId = "pw",
                        backendNodeId = "n1",
                        role = "textbox",
                        name = leakedSecret,
                        value = leakedSecret,
                        properties = listOf(HyAxProperty("protected", true)),
                    ),
                    HyAxNode(
                        nodeId = "dlg",
                        role = "dialog",
                        childIds = listOf("dlg-safe", "dlg-prot"),
                    ),
                    HyAxNode("dlg-safe", role = "StaticText", name = "Security check"),
                    HyAxNode(
                        nodeId = "dlg-prot",
                        role = "textbox",
                        name = dialogSecret,
                        value = dialogSecret,
                        properties = listOf(HyAxProperty("protected", true)),
                        childIds = listOf("dlg-prot-child"),
                    ),
                    HyAxNode("dlg-prot-child", role = "StaticText", name = dialogSecret),
                ),
            ),
        )
        val refs = StableRefRegistry()
        for (mode in HyObservationMode.entries) {
            val rendered = HyObservationRenderer.render(trees, refs, mode)
            assertFalse("mode=$mode leaked pw secret", rendered.text.contains(leakedSecret))
            assertFalse("mode=$mode leaked dialog secret", rendered.text.contains(dialogSecret))
        }
        val interactive = HyObservationRenderer.render(trees, refs, HyObservationMode.Interactive)
        assertTrue(interactive.text.contains("Security check"))
        assertTrue(interactive.text.contains("val=[REDACTED]"))
    }
}
