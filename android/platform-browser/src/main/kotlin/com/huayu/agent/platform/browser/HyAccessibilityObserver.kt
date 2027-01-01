package com.huayu.agent.platform.browser

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tier 3 foreground-only accessibility tree fallback converting Android [AccessibilityNodeInfo]
 * into the exact same Orca `ROLE_ALIAS` observation format (`sanitizeTrees`, `protected` redaction,
 * `stableRefs`, and `maxNodes`/`maxChars` hard budgets).
 *
 * Strictly foreground-only: refuses to observe background windows or null roots.
 */
class HyAccessibilityObserver(
    private val stableRefs: StableRefRegistry = StableRefRegistry(),
) {
    /**
     * Converts a foreground [AccessibilityNodeInfo] root into a rendered [HyObservationSnapshot].
     *
     * @param root Active window root node. Callers keep ownership unless [recycleRoot] is true.
     * @param isForeground Must be `true` when the target window is actively in the foreground.
     */
    fun observeForeground(
        root: AccessibilityNodeInfo?,
        isForeground: Boolean,
        windowLabel: String? = null,
        mode: HyObservationMode = HyObservationMode.Interactive,
        budget: HyObservationBudget = HyObservationBudget(),
        recycleRoot: Boolean = false,
    ): HyBrowserActionResult<HyObservationSnapshot> {
        if (!isForeground) {
            return HyBrowserActionResult.failure(
                backend = HyBrowserBackendKind.AccessibilityFallback,
                problem = HyBrowserErrors.permissionDenied("Accessibility fallback is foreground-only"),
            )
        }
        if (root == null) {
            return HyBrowserActionResult.failure(
                backend = HyBrowserBackendKind.AccessibilityFallback,
                problem = HyBrowserErrors.unavailable("No active foreground accessibility root"),
            )
        }

        val packageName = root.packageName?.toString().orEmpty()
        val label = windowLabel?.takeIf { it.isNotBlank() } ?: packageName.ifBlank { "foreground" }
        val maxWalkNodes = budget.clampedNodes() * 6
        val counter = AtomicInteger(1)
        val collected = ArrayList<HyAxNode>(64)

        try {
            val rootNodeId = walkNode(
                node = root,
                nodes = collected,
                counter = counter,
                maxWalkNodes = maxWalkNodes,
                ownsNode = recycleRoot,
            )
            if (rootNodeId != null) {
                collected.add(
                    0,
                    HyAxNode(
                        nodeId = "ax-root",
                        role = "RootWebArea",
                        name = HyObservationSpec.clean(label, 120),
                        ignored = false,
                        properties = emptyList(),
                        childIds = listOf(rootNodeId),
                    ),
                )
            }
        } catch (_: Throwable) {
            return HyBrowserActionResult.failure(
                backend = HyBrowserBackendKind.AccessibilityFallback,
                problem = HyBrowserErrors.internal("Failed to traverse accessibility tree"),
            )
        }

        val tree = HyAxTree(
            frame = HyAxFrame(frameId = "a11y", url = "app://$packageName"),
            nodes = collected,
        )
        val rendered = HyObservationRenderer.render(
            trees = listOf(tree),
            stableRefs = stableRefs,
            mode = mode,
            budget = budget,
        )
        return HyBrowserActionResult.success(
            backend = HyBrowserBackendKind.AccessibilityFallback,
            value = HyObservationSnapshot(
                tabId = "a11y-foreground",
                backend = HyBrowserBackendKind.AccessibilityFallback,
                mode = mode,
                url = "app://$packageName",
                title = label,
                text = rendered.text,
                nodeCount = rendered.nodeCount,
                truncated = rendered.truncated,
                refs = rendered.refs,
            ),
            summary = "Observed ${rendered.nodeCount} foreground nodes",
        )
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        nodes: MutableList<HyAxNode>,
        counter: AtomicInteger,
        maxWalkNodes: Int,
        ownsNode: Boolean,
    ): String? {
        if (nodes.size >= maxWalkNodes) {
            if (ownsNode) recycleQuietly(node)
            return null
        }
        try {
            val nodeId = "ax${counter.getAndIncrement()}"
            val viewId = node.viewIdResourceName?.takeIf { it.isNotBlank() }
            val backendKey = viewId ?: nodeId
            val isPassword = node.isPassword
            val role = mapAndroidRole(node)
            val labelText = (node.contentDescription ?: node.text)?.toString()
            val cleanedName = HyObservationSpec.clean(labelText, 120).ifEmpty { null }
            val props = ArrayList<HyAxProperty>(6)

            if (isPassword) {
                props.add(HyAxProperty("protected", true))
            }
            if (node.isFocused) props.add(HyAxProperty("focused", true))
            if (!node.isEnabled) props.add(HyAxProperty("disabled", true))
            if (node.isCheckable) props.add(HyAxProperty("checked", node.isChecked))
            if (node.isSelected) props.add(HyAxProperty("selected", true))

            val childIds = ArrayList<String>()
            if (!isPassword) {
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (nodes.size >= maxWalkNodes) break
                    val child = node.getChild(i) ?: continue
                    val cid = walkNode(
                        node = child,
                        nodes = nodes,
                        counter = counter,
                        maxWalkNodes = maxWalkNodes,
                        ownsNode = true,
                    )
                    if (cid != null) childIds.add(cid)
                }
            }

            nodes.add(
                HyAxNode(
                    nodeId = nodeId,
                    backendNodeId = backendKey,
                    role = role,
                    name = cleanedName,
                    value = if (isPassword) null else node.text?.toString()?.takeIf { it.isNotBlank() },
                    ignored = !node.isVisibleToUser && role == "generic",
                    properties = props,
                    childIds = childIds,
                ),
            )
            return nodeId
        } finally {
            if (ownsNode) recycleQuietly(node)
        }
    }

    private fun mapAndroidRole(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString().orEmpty()
        return when {
            cls.endsWith("EditText") -> "textbox"
            cls.endsWith("CheckBox") -> "checkbox"
            cls.endsWith("RadioButton") -> "radio"
            cls.endsWith("Switch") || cls.endsWith("ToggleButton") -> "switch"
            cls.endsWith("Spinner") -> "combobox"
            cls.endsWith("SeekBar") -> "slider"
            cls.endsWith("TabHost") || cls.endsWith("Tab") -> "tab"
            cls.endsWith("Button") || cls.endsWith("ImageButton") -> "button"
            cls.endsWith("ListView") || cls.endsWith("RecyclerView") -> "listbox"
            node.isEditable -> "textbox"
            node.isCheckable -> "checkbox"
            node.isClickable && node.isSelected -> "tab"
            node.isClickable -> "button"
            !node.text.isNullOrBlank() -> "StaticText"
            else -> "generic"
        }
    }

    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }
}
