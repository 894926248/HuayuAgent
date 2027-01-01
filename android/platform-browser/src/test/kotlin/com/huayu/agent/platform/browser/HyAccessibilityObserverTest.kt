package com.huayu.agent.platform.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyAccessibilityObserverTest {

    private class FakeAxSourceNode(
        override val packageName: CharSequence? = "com.example.bank",
        override val viewIdResourceName: String? = null,
        override val className: CharSequence? = "android.view.View",
        override val contentDescription: CharSequence? = null,
        override val text: CharSequence? = null,
        override val isPassword: Boolean = false,
        override val isFocused: Boolean = false,
        override val isEnabled: Boolean = true,
        override val isCheckable: Boolean = false,
        override val isChecked: Boolean = false,
        override val isSelected: Boolean = false,
        override val isEditable: Boolean = false,
        override val isClickable: Boolean = false,
        override val isVisibleToUser: Boolean = true,
        private val children: List<FakeAxSourceNode> = emptyList(),
    ) : HyAxSourceNode {
        var getChildCalls: Int = 0
        var recycleCalls: Int = 0

        override val childCount: Int get() = children.size

        override fun getChild(index: Int): HyAxSourceNode? {
            getChildCalls++
            return children.getOrNull(index)
        }

        override fun recycleQuietly() {
            recycleCalls++
        }
    }

    @Test
    fun passwordNodeSuppressesNameTextValueAndChildrenAcrossAllModes() {
        val secretText = "MyUltraSecretPassword!99"
        val secretDesc = "SecretDescValue!88"
        val secretChild = "SecretChildLeak!77"

        val passwordChild = FakeAxSourceNode(
            className = "android.widget.TextView",
            text = secretChild,
        )
        val passwordNode = FakeAxSourceNode(
            viewIdResourceName = "com.example.bank:id/login_pw",
            className = "android.widget.EditText",
            contentDescription = secretDesc,
            text = secretText,
            isPassword = true,
            isEditable = true,
            children = listOf(passwordChild),
        )
        val emailNode = FakeAxSourceNode(
            viewIdResourceName = "com.example.bank:id/email",
            className = "android.widget.EditText",
            contentDescription = "Email",
            text = "alice@example.com",
            isEditable = true,
        )
        val submitNode = FakeAxSourceNode(
            viewIdResourceName = "com.example.bank:id/submit",
            className = "android.widget.Button",
            text = "Sign in",
            isClickable = true,
        )
        val root = FakeAxSourceNode(
            className = "android.widget.FrameLayout",
            children = listOf(emailNode, passwordNode, submitNode),
        )

        val observer = HyAccessibilityObserver()
        for (mode in HyObservationMode.entries) {
            val result = observer.observeNode(
                root = root,
                isForeground = true,
                windowLabel = "Bank Login",
                mode = mode,
            )
            assertTrue("mode=$mode should succeed", result.ok)
            val snap = result.value
            assertNotNull(snap)
            assertFalse("mode=$mode leaked password text", snap!!.text.contains(secretText))
            assertFalse("mode=$mode leaked password desc", snap.text.contains(secretDesc))
            assertFalse("mode=$mode leaked password child", snap.text.contains(secretChild))

            if (mode != HyObservationMode.Readable) {
                assertTrue("mode=$mode should still show email", snap.text.contains("Email"))
                assertTrue("mode=$mode should still show redacted marker", snap.text.contains("val=[REDACTED]"))
                val protectedRefs = snap.refs.values.filter { it.protected }
                assertEquals("mode=$mode expected 1 protected ref", 1, protectedRefs.size)
                assertEquals("mode=$mode protected ref name must be empty", "", protectedRefs.single().name)
                assertFalse(protectedRefs.single().name.contains(secretText))
                assertFalse(protectedRefs.single().name.contains(secretDesc))
            }
        }
        assertEquals("Password child subtree must never be traversed", 0, passwordNode.getChildCalls)
    }

    @Test
    fun sensitiveViewIdEditableFieldSuppressesSecretEvenWhenIsPasswordFalse() {
        val secretApiKey = "sk-live-secret-token-xyz"
        val apiKeyNode = FakeAxSourceNode(
            viewIdResourceName = "com.example.app:id/api_key",
            className = "android.widget.EditText",
            contentDescription = secretApiKey,
            text = secretApiKey,
            isPassword = false,
            isEditable = true,
        )
        val root = FakeAxSourceNode(
            className = "android.widget.LinearLayout",
            children = listOf(apiKeyNode),
        )
        val observer = HyAccessibilityObserver()
        val interactive = observer.observeNode(root, isForeground = true, mode = HyObservationMode.Interactive)
        assertTrue(interactive.ok)
        assertFalse(interactive.value!!.text.contains(secretApiKey))
        assertTrue(interactive.value!!.text.contains("val=[REDACTED]"))
        val ref = interactive.value!!.refs.values.single()
        assertTrue(ref.protected)
        assertEquals("", ref.name)

        val readable = observer.observeNode(root, isForeground = true, mode = HyObservationMode.Readable)
        assertTrue(readable.ok)
        assertFalse(readable.value!!.text.contains(secretApiKey))

        val full = observer.observeNode(root, isForeground = true, mode = HyObservationMode.Full)
        assertTrue(full.ok)
        assertFalse(full.value!!.text.contains(secretApiKey))
    }

    @Test
    fun rejectsBackgroundObservation() {
        val root = FakeAxSourceNode(text = "anything")
        val res = HyAccessibilityObserver().observeNode(root, isForeground = false)
        assertFalse(res.ok)
        assertEquals("PERMISSION_DENIED", res.problem?.code)
    }
}
