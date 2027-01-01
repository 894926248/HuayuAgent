package com.huayu.agent.platform.browser

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Orca `observation.js`-compatible role constants, tree sanitization, password redaction,
 * stable ref registry, and hard-budget renderers shared by all three `HyBrowser` tiers.
 */
object HyObservationSpec {
    const val SOURCE_INTERACTIVE: String = "source: ax-interactive"
    const val SOURCE_DIFF: String = "source: ax diff"
    const val REDACTED_VALUE: String = "[REDACTED]"

    val INTERACTIVE_ROLES: Set<String> = setOf(
        "button",
        "link",
        "textbox",
        "searchbox",
        "checkbox",
        "radio",
        "combobox",
        "listbox",
        "menuitem",
        "menuitemcheckbox",
        "menuitemradio",
        "option",
        "slider",
        "spinbutton",
        "switch",
        "tab",
        "treeitem",
    )

    val CONTEXT_BANNER_ROLES: Set<String> = setOf(
        "dialog",
        "alertdialog",
        "alert",
        "status",
    )

    val ROLE_ALIAS: Map<String, String> = mapOf(
        "button" to "btn",
        "link" to "lnk",
        "textbox" to "inp",
        "searchbox" to "inp",
        "checkbox" to "chk",
        "radio" to "rad",
        "combobox" to "sel",
        "listbox" to "sel",
        "menuitem" to "mnu",
        "menuitemcheckbox" to "mnu",
        "menuitemradio" to "mnu",
        "option" to "opt",
        "slider" to "sld",
        "spinbutton" to "num",
        "switch" to "sw",
        "tab" to "tab",
        "treeitem" to "tree",
    )

    private val NON_TEXT_CONTAINER_ROLES: Set<String> = setOf(
        "RootWebArea",
        "WebArea",
        "generic",
        "none",
        "presentation",
        "image",
    )

    private val STATE_PROP_NAMES: Set<String> = setOf(
        "checked",
        "selected",
        "expanded",
        "disabled",
    )

    fun aliasFor(role: String): String = ROLE_ALIAS[role] ?: role

    fun clean(value: Any?, maxLen: Int = 120): String {
        val normalized = (value?.toString() ?: "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (normalized.length > maxLen) {
            normalized.take((maxLen - 1).coerceAtLeast(0)) + "…"
        } else {
            normalized
        }
    }

    fun jsonQuote(value: String): String = JSONObject.quote(value)

    fun propMap(node: HyAxNode): Map<String, Any?> {
        if (node.properties.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Any?>(node.properties.size)
        for (prop in node.properties) {
            out[prop.name] = prop.value
        }
        return out
    }

    private val SENSITIVE_AUTOCOMPLETE_TOKENS = setOf(
        "password",
        "new-password",
        "current-password",
        "one-time-code",
        "cc-number",
        "cc-csc",
        "cc-exp",
    )

    private val SENSITIVE_NAME_REGEX = Regex(
        "(?i)(?:^|[_\\-.\\s])(password|passwd|passcode|otp|totp|2fa|mfa|cvv|cvc|secret|api[_-]?key|access[_-]?token)(?:$|[_\\-.\\s])",
    )

    internal fun isSensitiveFieldName(raw: String): Boolean =
        raw.isNotBlank() && SENSITIVE_NAME_REGEX.containsMatchIn(raw)

    fun isProtected(props: Map<String, Any?>): Boolean {
        val flag = props["protected"]
        if (flag == true || flag?.toString().equals("true", ignoreCase = true)) return true
        val type = (props["type"] ?: props["inputType"])?.toString()?.lowercase()
        if (type == "password") return true
        val autocomplete = props["autocomplete"]?.toString()?.lowercase()
        if (!autocomplete.isNullOrBlank() && SENSITIVE_AUTOCOMPLETE_TOKENS.any { autocomplete.contains(it) }) {
            return true
        }
        return false
    }

    fun isProtectedNode(node: HyAxNode, props: Map<String, Any?> = propMap(node)): Boolean {
        if (isProtected(props)) return true
        if (node.role == "textbox" || node.role == "searchbox") {
            val name = node.name.orEmpty()
            val propName = props["name"]?.toString().orEmpty()
            if (propName.isNotBlank() && SENSITIVE_NAME_REGEX.containsMatchIn(propName)) return true
            if (name.isNotBlank() && SENSITIVE_NAME_REGEX.containsMatchIn(name) && isTruthy(props["password"])) {
                return true
            }
        }
        return false
    }

    fun isTruthy(value: Any?): Boolean = value == true || value?.toString().equals("true", ignoreCase = true)

    fun sanitizeTrees(trees: List<HyAxTree>): List<HyAxTree> = trees.map { entry ->
        val byId = HashMap<String, HyAxNode>(entry.nodes.size)
        for (node in entry.nodes) {
            byId[node.nodeId] = node
        }

        fun collectVisibleChildren(id: String, seen: Set<String>): List<String> {
            if (id in seen) return emptyList()
            val node = byId[id] ?: return emptyList()
            if (node.role == "InlineTextBox") return emptyList()
            if (!node.ignored) return listOf(id)
            val nextSeen = seen + id
            return node.childIds.flatMap { childId -> collectVisibleChildren(childId, nextSeen) }
        }

        // Collect every descendant beneath protected nodes so stripped children cannot
        // become orphaned top-level roots in renderFull / renderReadable.
        val protectedDescendantIds = HashSet<String>()
        fun markProtectedSubtree(id: String) {
            if (!protectedDescendantIds.add(id)) return
            val target = byId[id] ?: return
            for (cid in target.childIds) markProtectedSubtree(cid)
        }
        for (node in entry.nodes) {
            val props = propMap(node)
            if (isProtectedNode(node, props)) {
                for (cid in node.childIds) markProtectedSubtree(cid)
            }
        }

        val sanitizedNodes = entry.nodes
            .filter { node -> !node.ignored && node.role != "InlineTextBox" && node.nodeId !in protectedDescendantIds }
            .map { node ->
                val props = propMap(node)
                val protectedValue = isProtectedNode(node, props)
                var childIds = if (protectedValue) {
                    emptyList()
                } else {
                    node.childIds.flatMap { childId -> collectVisibleChildren(childId, emptySet()) }
                }

                val leaf = if (childIds.size == 1) byId[childIds[0]] else null
                if (
                    !node.name.isNullOrEmpty() &&
                    leaf?.role == "StaticText" &&
                    leaf.name == node.name &&
                    leaf.value.isNullOrEmpty() &&
                    leaf.properties.none { it.name in STATE_PROP_NAMES } &&
                    leaf.childIds.all { byId[it]?.role == "InlineTextBox" }
                ) {
                    childIds = emptyList()
                }

                if (protectedValue) {
                    val safeProps = node.properties
                        .filterNot { it.name == "value" }
                        .let { list ->
                            if (list.any { it.name == "protected" }) list
                            else list + HyAxProperty("protected", true)
                        }
                    val safeName = if (!node.value.isNullOrEmpty() && node.name == node.value) null else node.name
                    node.copy(
                        name = safeName,
                        value = null,
                        properties = safeProps,
                        childIds = emptyList(),
                    )
                } else {
                    node.copy(childIds = childIds)
                }
            }

        entry.copy(nodes = sanitizedNodes)
    }

    /**
     * Parses a JSON array produced by `HyObservationScript` or CDP `Accessibility.getFullAXTree`
     * into strongly typed [HyAxTree] entries.
     */
    fun parseTreesJson(treesJson: JSONArray): List<HyAxTree> {
        val result = ArrayList<HyAxTree>(treesJson.length())
        for (i in 0 until treesJson.length()) {
            val obj = treesJson.optJSONObject(i) ?: continue
            val frameObj = obj.optJSONObject("frame")
            val frame = HyAxFrame(
                frameId = frameObj?.optString("frameId")?.ifBlank { "frame:$i" } ?: "frame:$i",
                url = frameObj?.optString("url")?.ifBlank { null },
            )
            val nodesArr = obj.optJSONObject("tree")?.optJSONArray("nodes")
                ?: obj.optJSONArray("nodes")
                ?: JSONArray()
            val nodes = ArrayList<HyAxNode>(nodesArr.length())
            for (j in 0 until nodesArr.length()) {
                val n = nodesArr.optJSONObject(j) ?: continue
                val roleValue = when (val rawRole = n.opt("role")) {
                    is JSONObject -> rawRole.optString("value", "")
                    is String -> rawRole
                    else -> ""
                }
                val nameValue = when (val rawName = n.opt("name")) {
                    is JSONObject -> rawName.optString("value").ifEmpty { null }
                    is String -> rawName.ifEmpty { null }
                    else -> null
                }
                val valueStr = when (val rawVal = n.opt("value")) {
                    is JSONObject -> rawVal.opt("value")?.toString()?.ifEmpty { null }
                    null, JSONObject.NULL -> null
                    else -> rawVal.toString().ifEmpty { null }
                }
                val propsArr = n.optJSONArray("properties")
                val props = if (propsArr != null) {
                    buildList(propsArr.length()) {
                        for (k in 0 until propsArr.length()) {
                            val p = propsArr.optJSONObject(k) ?: continue
                            val propName = p.optString("name", "")
                            if (propName.isBlank()) continue
                            val rawPropVal = p.opt("value")
                            val unwrapped = if (rawPropVal is JSONObject) rawPropVal.opt("value") else rawPropVal
                            add(HyAxProperty(propName, if (unwrapped == JSONObject.NULL) null else unwrapped))
                        }
                    }
                } else {
                    emptyList()
                }
                val childArr = n.optJSONArray("childIds")
                val childIds = if (childArr != null) {
                    buildList(childArr.length()) {
                        for (k in 0 until childArr.length()) {
                            childArr.optString(k).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                } else {
                    emptyList()
                }
                nodes.add(
                    HyAxNode(
                        nodeId = n.optString("nodeId", "n$j"),
                        backendNodeId = n.optString("backendDOMNodeId")
                            .ifBlank { n.optString("backendNodeId") }
                            .ifBlank { null },
                        role = roleValue,
                        name = nameValue,
                        value = valueStr,
                        ignored = n.optBoolean("ignored", false),
                        properties = props,
                        childIds = childIds,
                    ),
                )
            }
            result.add(HyAxTree(frame = frame, nodes = nodes))
        }
        return result
    }

    internal fun isNonTextContainer(role: String): Boolean = role in NON_TEXT_CONTAINER_ROLES
}

data class HyAxProperty(
    val name: String,
    val value: Any?,
)

data class HyAxFrame(
    val frameId: String,
    val url: String? = null,
)

data class HyAxNode(
    val nodeId: String,
    val backendNodeId: String? = null,
    val role: String,
    val name: String? = null,
    val value: String? = null,
    val ignored: Boolean = false,
    val properties: List<HyAxProperty> = emptyList(),
    val childIds: List<String> = emptyList(),
)

data class HyAxTree(
    val frame: HyAxFrame,
    val nodes: List<HyAxNode>,
)

data class StableRefEntry(
    val ref: String,
    val frameId: String,
    val backendNodeId: String,
    val role: String,
    val name: String,
    val protected: Boolean,
)

/**
 * Maintains stable `e1`, `e2`, ... element references across repeated observations of the same tab.
 */
class StableRefRegistry {
    private val nextCounter = AtomicLong(1L)
    private val keyToEntry = ConcurrentHashMap<String, StableRefEntry>()
    private val refToEntry = ConcurrentHashMap<String, StableRefEntry>()

    fun clear() {
        keyToEntry.clear()
        refToEntry.clear()
        nextCounter.set(1L)
    }

    fun assign(
        frameId: String,
        backendNodeId: String,
        role: String,
        name: String,
        protected: Boolean,
    ): StableRefEntry {
        val compositeKey = "$frameId:$backendNodeId"
        val existing = keyToEntry[compositeKey]
        if (existing != null) {
            val updated = existing.copy(role = role, name = name, protected = protected)
            keyToEntry[compositeKey] = updated
            refToEntry[updated.ref] = updated
            return updated
        }
        val ref = "e${nextCounter.getAndIncrement()}"
        val entry = StableRefEntry(
            ref = ref,
            frameId = frameId,
            backendNodeId = backendNodeId,
            role = role,
            name = name,
            protected = protected,
        )
        keyToEntry[compositeKey] = entry
        refToEntry[ref] = entry
        return entry
    }

    fun lookupByFrameAndNode(frameId: String, backendNodeId: String): StableRefEntry? =
        keyToEntry["$frameId:$backendNodeId"]

    fun lookupByRef(ref: String): StableRefEntry? = refToEntry[ref]

    fun snapshotMap(): Map<String, HyStableRefInfo> = refToEntry.entries.associate { (ref, entry) ->
        ref to HyStableRefInfo(
            ref = ref,
            frameId = entry.frameId,
            role = entry.role,
            alias = HyObservationSpec.aliasFor(entry.role),
            name = if (entry.protected) HyObservationSpec.clean(entry.name, 96) else entry.name,
            protected = entry.protected,
        )
    }

    /**
     * Populates stable refs for every interactive node present in [trees] that carries a node key.
     */
    fun syncFromTrees(trees: List<HyAxTree>) {
        for (entry in trees) {
            val frameId = entry.frame.frameId
            for (node in entry.nodes) {
                if (node.ignored) continue
                if (node.role !in HyObservationSpec.INTERACTIVE_ROLES) continue
                val key = node.backendNodeId ?: continue
                val props = HyObservationSpec.propMap(node)
                assign(
                    frameId = frameId,
                    backendNodeId = key,
                    role = node.role,
                    name = HyObservationSpec.clean(node.name, 96),
                    protected = HyObservationSpec.isProtectedNode(node, props),
                )
            }
        }
    }
}

data class HyRenderedObservation(
    val text: String,
    val nodeCount: Int,
    val truncated: Boolean,
    val refs: Map<String, HyStableRefInfo>,
)

data class HyObservationDiffNode(
    val ref: String,
    val role: String,
    val name: String,
    val value: String? = null,
    val extra: Map<String, Any?> = emptyMap(),
)

/**
 * Pure Kotlin renderer mirroring `renderInteractiveObservation`, `renderReadableObservation`,
 * `renderAxObservation`, and `renderObservationDiff` from Orca `observation.js`.
 */
object HyObservationRenderer {
    private const val INTERACTIVE_OVERFLOW_SUFFIX =
        " (truncated; pass mode=\"full\", selector, or larger maxNodes if needed)"
    private const val READABLE_OVERFLOW_MARKER = "\n[readable text truncated]"
    private const val FULL_OVERFLOW_MARKER = "\n[observation truncated]"

    fun render(
        trees: List<HyAxTree>,
        stableRefs: StableRefRegistry,
        mode: HyObservationMode = HyObservationMode.Interactive,
        budget: HyObservationBudget = HyObservationBudget(),
    ): HyRenderedObservation {
        val sanitized = HyObservationSpec.sanitizeTrees(trees)
        stableRefs.syncFromTrees(sanitized)
        return when (mode) {
            HyObservationMode.Interactive -> renderInteractive(sanitized, stableRefs, budget)
            HyObservationMode.Readable -> renderReadable(sanitized, budget)
            HyObservationMode.Full -> renderFull(sanitized, stableRefs, budget)
        }
    }

    fun renderInteractive(
        trees: List<HyAxTree>,
        stableRefs: StableRefRegistry,
        budget: HyObservationBudget = HyObservationBudget(),
    ): HyRenderedObservation {
        val nodeLimit = budget.clampedNodes()
        val charLimit = budget.clampedChars(HyObservationMode.Interactive)
        val lines = mutableListOf(HyObservationSpec.SOURCE_INTERACTIVE, "---")
        var totalChars = lines.joinToString("\n").length
        var count = 0
        var truncated = false
        val usedRefs = LinkedHashMap<String, HyStableRefInfo>()
        // Reserve worst-case footer length including overflow marker so final output never exceeds charLimit.
        val reservedFooterChars = "\n---\ninteractive: $nodeLimit$INTERACTIVE_OVERFLOW_SUFFIX".length

        fun pushLine(line: String): Boolean {
            if (totalChars + 1 + line.length + reservedFooterChars > charLimit) {
                truncated = true
                return false
            }
            lines.add(line)
            totalChars += line.length + 1
            return true
        }

        for ((index, entry) in trees.withIndex()) {
            val frame = entry.frame
            val label = frame.url?.let { HyObservationSpec.clean(it, 140) } ?: frame.frameId
            if (index == 0) {
                val root = entry.nodes.firstOrNull { !it.ignored && (it.role == "RootWebArea" || it.role == "WebArea") }
                val title = HyObservationSpec.clean(root?.name, 120)
                val pageLine = if (title.isNotEmpty()) {
                    "page: ${HyObservationSpec.jsonQuote(title)} $label"
                } else {
                    "page: $label"
                }
                if (!pushLine(pageLine)) break
            } else {
                if (!pushLine("frame[${frame.frameId}]: $label")) break
            }

            val byId = HashMap<String, HyAxNode>(entry.nodes.size)
            for (n in entry.nodes) byId[n.nodeId] = n

            fun bannerText(node: HyAxNode): String {
                if (HyObservationSpec.isProtectedNode(node)) return ""
                val direct = HyObservationSpec.clean(node.name, 140)
                if (direct.isNotEmpty()) return direct
                val parts = mutableListOf<String>()
                val seen = HashSet<String>()
                var joinedLen = 0
                fun walk(id: String) {
                    if (id in seen || joinedLen >= 140) return
                    seen.add(id)
                    val cur = byId[id] ?: return
                    if (cur.ignored || HyObservationSpec.isProtectedNode(cur)) return
                    if (cur.role == "StaticText" && !cur.name.isNullOrBlank()) {
                        val cleaned = HyObservationSpec.clean(cur.name, 140)
                        if (cleaned.isNotEmpty()) {
                            parts.add(cleaned)
                            joinedLen += cleaned.length + 1
                        }
                        return
                    }
                    for (cid in cur.childIds) walk(cid)
                }
                for (cid in node.childIds) walk(cid)
                return HyObservationSpec.clean(parts.joinToString(" "), 140)
            }

            for (node in entry.nodes) {
                if (node.ignored) continue
                val role = node.role
                if (role == "heading") {
                    val heading = HyObservationSpec.clean(node.name, 120)
                    if (heading.isNotEmpty()) {
                        val props = HyObservationSpec.propMap(node)
                        val level = (props["level"]?.toString()?.toIntOrNull() ?: 2).coerceIn(1, 6)
                        if (!pushLine("${"#".repeat(level)} $heading")) break
                    }
                    continue
                }
                if (role in HyObservationSpec.CONTEXT_BANNER_ROLES) {
                    val msg = bannerText(node)
                    if (msg.isNotEmpty() && !pushLine("!$role: ${HyObservationSpec.jsonQuote(msg)}")) break
                    continue
                }
                if (role !in HyObservationSpec.INTERACTIVE_ROLES) continue
                if (count >= nodeLimit) {
                    truncated = true
                    break
                }

                val backendId = node.backendNodeId ?: continue
                val refEntry = stableRefs.lookupByFrameAndNode(frame.frameId, backendId) ?: continue
                val props = HyObservationSpec.propMap(node)
                val isProtected = HyObservationSpec.isProtectedNode(node, props)
                val alias = HyObservationSpec.aliasFor(role)
                val name = HyObservationSpec.clean(node.name, 96)
                val rawVal = if (isProtected) {
                    ""
                } else {
                    HyObservationSpec.clean(node.value ?: props["value"], 64)
                }

                val flags = mutableListOf<String>()
                if (isProtected) {
                    flags.add("password")
                    flags.add("val=${HyObservationSpec.REDACTED_VALUE}")
                } else if (rawVal.isNotEmpty() && rawVal != name) {
                    flags.add("val=${HyObservationSpec.jsonQuote(rawVal)}")
                }
                if (HyObservationSpec.isTruthy(props["focused"])) flags.add("focused")
                val checked = props["checked"]
                if (checked != null && checked != false && !checked.toString().equals("false", ignoreCase = true)) {
                    flags.add("checked=$checked")
                }
                if (HyObservationSpec.isTruthy(props["selected"])) flags.add("selected")
                props["expanded"]?.let { flags.add("expanded=$it") }
                if (HyObservationSpec.isTruthy(props["disabled"])) flags.add("disabled")
                if (HyObservationSpec.isTruthy(props["required"])) flags.add("required")

                val parts = mutableListOf("[${refEntry.ref}]$alias")
                if (name.isNotEmpty()) parts.add(HyObservationSpec.jsonQuote(name))
                if (flags.isNotEmpty()) parts.add(flags.joinToString(","))
                if (!pushLine(parts.joinToString(" "))) break

                usedRefs[refEntry.ref] = HyStableRefInfo(
                    ref = refEntry.ref,
                    frameId = frame.frameId,
                    role = role,
                    alias = alias,
                    name = name,
                    protected = isProtected,
                )
                count++
            }
            if (truncated) break
        }

        lines.add("---")
        val suffix = if (truncated) INTERACTIVE_OVERFLOW_SUFFIX else ""
        lines.add("interactive: $count$suffix")
        val renderedText = lines.joinToString("\n").let { text ->
            if (text.length <= charLimit) text
            else {
                truncated = true
                val marker = "\n---\ninteractive: $count (truncated)"
                text.take((charLimit - marker.length).coerceAtLeast(0)) + marker
            }
        }
        return HyRenderedObservation(
            text = renderedText,
            nodeCount = count,
            truncated = truncated,
            refs = usedRefs,
        )
    }

    fun renderReadable(
        trees: List<HyAxTree>,
        budget: HyObservationBudget = HyObservationBudget(maxChars = HyObservationBudget.DEFAULT_MAX_CHARS_READABLE),
    ): HyRenderedObservation {
        val charLimit = budget.clampedChars(HyObservationMode.Readable)
        val contentLimit = (charLimit - READABLE_OVERFLOW_MARKER.length).coerceAtLeast(0)
        val buffer = StringBuilder()
        var truncated = false
        var nodeCount = 0

        fun append(text: String) {
            if (text.isEmpty() || truncated) return
            if (buffer.length + text.length > contentLimit) {
                val remain = contentLimit - buffer.length
                if (remain > 0) buffer.append(text.take(remain))
                truncated = true
                return
            }
            buffer.append(text)
        }

        for ((index, entry) in trees.withIndex()) {
            val rawNodes = entry.nodes.filter { !it.ignored && it.role != "InlineTextBox" }
            if (rawNodes.isEmpty()) continue
            val byId = HashMap<String, HyAxNode>(rawNodes.size)
            val childSet = HashSet<String>()
            for (n in rawNodes) {
                byId[n.nodeId] = n
                childSet.addAll(n.childIds)
            }
            val root = rawNodes.firstOrNull {
                it.nodeId !in childSet || it.role == "RootWebArea" || it.role == "WebArea"
            } ?: rawNodes.first()

            if (index == 0) {
                val title = HyObservationSpec.clean(root.name, 160)
                if (title.isNotEmpty()) append("# $title\n")
                entry.frame.url?.let { append("URL: ${HyObservationSpec.clean(it, 200)}\n\n") }
            } else {
                entry.frame.url?.let { append("\n---\nFrame: ${HyObservationSpec.clean(it, 180)}\n") }
            }

            val seen = HashSet<String>()
            fun walk(node: HyAxNode, parentName: String) {
                if (truncated || !seen.add(node.nodeId)) return
                val props = HyObservationSpec.propMap(node)
                if (HyObservationSpec.isProtectedNode(node, props)) return
                nodeCount++

                when (node.role) {
                    "heading" -> {
                        val t = HyObservationSpec.clean(node.name, 240)
                        if (t.isNotEmpty()) {
                            val level = (props["level"]?.toString()?.toIntOrNull() ?: 2).coerceIn(1, 6)
                            append("\n${"#".repeat(level)} $t\n")
                        }
                        return
                    }
                    "listitem" -> append("\n- ")
                    "paragraph", "row", "article", "section" -> append("\n")
                    "cell", "gridcell", "columnheader", "rowheader" -> append(" | ")
                    "StaticText" -> {
                        val t = HyObservationSpec.clean(node.name, 1000)
                        if (t.isNotEmpty() && t != parentName) append("$t ")
                        return
                    }
                }

                val selfName = HyObservationSpec.clean(node.name, 300)
                val children = node.childIds.mapNotNull { byId[it] }
                if (children.isEmpty() && selfName.isNotEmpty() && !HyObservationSpec.isNonTextContainer(node.role)) {
                    if (selfName != parentName) append("$selfName ")
                    return
                }
                val nextParent = selfName.ifEmpty { parentName }
                for (child in children) {
                    walk(child, nextParent)
                    if (truncated) break
                }
            }

            walk(root, "")
            if (truncated) break
        }

        val normalized = buffer.toString()
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        val finalText = if (truncated) "$normalized$READABLE_OVERFLOW_MARKER" else normalized
        return HyRenderedObservation(
            text = finalText,
            nodeCount = nodeCount,
            truncated = truncated,
            refs = emptyMap(),
        )
    }

    fun renderFull(
        trees: List<HyAxTree>,
        stableRefs: StableRefRegistry,
        budget: HyObservationBudget = HyObservationBudget(maxChars = HyObservationBudget.DEFAULT_MAX_CHARS_FULL),
    ): HyRenderedObservation {
        val charLimit = budget.clampedChars(HyObservationMode.Full)
        val contentLimit = (charLimit - FULL_OVERFLOW_MARKER.length).coerceAtLeast(0)
        val nodeLimit = budget.clampedNodes()
        val sb = StringBuilder()
        var nodeCount = 0
        var truncated = false
        val usedRefs = LinkedHashMap<String, HyStableRefInfo>()

        fun appendLine(line: String): Boolean {
            if (sb.length + line.length + 1 > contentLimit) {
                truncated = true
                return false
            }
            sb.append(line).append('\n')
            return true
        }

        for ((index, entry) in trees.withIndex()) {
            val frame = entry.frame
            val byId = HashMap<String, HyAxNode>(entry.nodes.size)
            val childSet = HashSet<String>()
            for (n in entry.nodes) {
                byId[n.nodeId] = n
                childSet.addAll(n.childIds)
            }
            val roots = entry.nodes.filter { it.nodeId !in childSet }
            val startNodes = if (roots.isNotEmpty()) roots else entry.nodes.take(1)

            val label = frame.url?.let { HyObservationSpec.clean(it, 160) } ?: frame.frameId
            val header = if (index == 0) "page: $label" else "frame[${frame.frameId}]: $label"
            if (!appendLine(header)) break

            val seen = HashSet<String>()
            fun walk(node: HyAxNode, depth: Int) {
                if (truncated || !seen.add(node.nodeId)) return
                if (nodeCount >= nodeLimit) {
                    truncated = true
                    return
                }
                val props = HyObservationSpec.propMap(node)
                val isProtected = HyObservationSpec.isProtectedNode(node, props)
                val refEntry = node.backendNodeId?.let { stableRefs.lookupByFrameAndNode(frame.frameId, it) }
                val indent = "  ".repeat(depth.coerceAtMost(12))
                val prefix = if (refEntry != null) "[${refEntry.ref}] " else ""
                val name = HyObservationSpec.clean(node.name, 120)
                val valPart = when {
                    isProtected -> " password val=${HyObservationSpec.REDACTED_VALUE}"
                    !node.value.isNullOrBlank() -> " val=${HyObservationSpec.jsonQuote(HyObservationSpec.clean(node.value, 64))}"
                    else -> ""
                }
                val namePart = if (name.isNotEmpty()) " ${HyObservationSpec.jsonQuote(name)}" else ""
                if (!appendLine("$indent$prefix${node.role}$namePart$valPart")) return
                nodeCount++

                if (refEntry != null) {
                    usedRefs[refEntry.ref] = HyStableRefInfo(
                        ref = refEntry.ref,
                        frameId = frame.frameId,
                        role = node.role,
                        alias = HyObservationSpec.aliasFor(node.role),
                        name = name,
                        protected = isProtected,
                    )
                }

                if (isProtected) return
                for (cid in node.childIds) {
                    val child = byId[cid] ?: continue
                    walk(child, depth + 1)
                    if (truncated) break
                }
            }

            for (root in startNodes) {
                walk(root, 0)
                if (truncated) break
            }
            if (truncated) break
        }

        val raw = sb.toString().trimEnd()
        val finalText = if (truncated) "$raw$FULL_OVERFLOW_MARKER" else raw
        return HyRenderedObservation(
            text = finalText,
            nodeCount = nodeCount,
            truncated = truncated,
            refs = usedRefs,
        )
    }

    fun renderObservationDiff(nodes: List<HyObservationDiffNode>, removed: List<String>): String {
        val lines = mutableListOf(HyObservationSpec.SOURCE_DIFF)
        for (node in nodes) {
            val valSegment = if (node.value != null) {
                " value=${HyObservationSpec.jsonQuote(node.value)}"
            } else {
                ""
            }
            val extraJson = JSONObject()
            for ((k, v) in node.extra) {
                if (k in setOf("ref", "role", "name", "value", "frameId")) continue
                extraJson.put(k, v ?: JSONObject.NULL)
            }
            lines.add("[${node.ref}]${node.role} ${HyObservationSpec.jsonQuote(node.name)}$valSegment $extraJson")
        }
        if (removed.isNotEmpty()) {
            lines.add("removed: ${removed.joinToString(", ")}")
        }
        return lines.joinToString("\n")
    }
}

/**
 * Result of read-only login / 2FA / CAPTCHA challenge detection over observation trees.
 */
data class HyChallengeDetection(
    val primaryReason: HyNeedsYouReason,
    val indicator: String,
    val flags: Set<HyNeedsYouReason>,
)

/**
 * Pure Kotlin read-only detector shared across CDP, Accessibility fallback, and unit tests.
 *
 * Redline: strictly read-only detection. NEVER attempts to solve, click through, wait out,
 * or bypass login, 2FA, or CAPTCHA challenges.
 */
object HyChallengeDetector {
    private val CAPTCHA_URL_MARKERS = listOf(
        "recaptcha",
        "hcaptcha",
        "challenges.cloudflare.com",
        "arkoselabs",
        "funcaptcha",
        "geetest",
    )

    private val CAPTCHA_TEXT_MARKERS = listOf(
        "verify you are human",
        "are you a robot",
        "just a moment...",
        "checking your browser",
        "security verification",
        "cf-turnstile",
        "recaptcha",
        "hcaptcha",
        "altcha",
        "人机验证",
        "安全验证",
        "请完成验证",
    )

    private val TWO_FA_INPUT_MARKERS = listOf(
        "one-time-code",
        "otp",
        "totp",
        "2fa",
        "mfa",
        "authenticator",
        "two-factor",
    )

    private val TWO_FA_URL_MARKERS = listOf(
        "verify",
        "challenge",
        "2fa",
        "mfa",
        "otp",
        "two-factor",
    )

    private val TWO_FA_TEXT_MARKERS = listOf(
        "two-factor",
        "2-step verification",
        "verification code",
        "authenticator app",
        "双重验证",
        "验证码",
    )

    fun detect(
        trees: List<HyAxTree>,
        url: String = "",
        title: String = "",
    ): HyChallengeDetection? {
        val lowerUrl = url.lowercase()
        val flags = LinkedHashSet<HyNeedsYouReason>()
        var captchaIndicator: String? = null
        var twoFaIndicator: String? = null
        var loginIndicator: String? = null

        val textParts = StringBuilder()
        if (title.isNotBlank()) textParts.append(title.lowercase()).append(' ')

        for (entry in trees) {
            val frameUrl = entry.frame.url?.lowercase().orEmpty()
            if (captchaIndicator == null) {
                CAPTCHA_URL_MARKERS.firstOrNull { frameUrl.contains(it) }?.let {
                    captchaIndicator = "iframe:$it"
                    flags.add(HyNeedsYouReason.CaptchaDetected)
                }
            }
            for (node in entry.nodes) {
                if (node.ignored) continue
                val nameLower = node.name?.lowercase().orEmpty()
                if (nameLower.isNotBlank() && textParts.length < 4000) {
                    textParts.append(nameLower).append(' ')
                }
                val props = HyObservationSpec.propMap(node)
                val autocomplete = props["autocomplete"]?.toString()?.lowercase().orEmpty()
                val propName = props["name"]?.toString()?.lowercase().orEmpty()
                val typeAttr = (props["type"] ?: props["inputType"])?.toString()?.lowercase().orEmpty()

                if (twoFaIndicator == null && (node.role == "textbox" || node.role == "spinbutton")) {
                    val combined = "$autocomplete $propName $nameLower"
                    if (TWO_FA_INPUT_MARKERS.any { combined.contains(it) }) {
                        twoFaIndicator = "otp_input"
                        flags.add(HyNeedsYouReason.TwoFactorRequired)
                    }
                }
                if (loginIndicator == null && (node.role == "textbox" || node.role == "searchbox")) {
                    if (typeAttr == "password" || autocomplete.contains("password") ||
                        (HyObservationSpec.isProtected(props) && !autocomplete.startsWith("cc-"))
                    ) {
                        loginIndicator = "password_input"
                        flags.add(HyNeedsYouReason.LoginRequired)
                    }
                }
            }
        }

        val combinedText = textParts.toString()
        if (captchaIndicator == null) {
            CAPTCHA_TEXT_MARKERS.firstOrNull { combinedText.contains(it) || lowerUrl.contains(it) }?.let {
                captchaIndicator = it
                flags.add(HyNeedsYouReason.CaptchaDetected)
            }
        }
        if (twoFaIndicator == null) {
            val urlMatches = TWO_FA_URL_MARKERS.any { lowerUrl.contains(it) }
            if (urlMatches) {
                TWO_FA_TEXT_MARKERS.firstOrNull { combinedText.contains(it) }?.let {
                    twoFaIndicator = it
                    flags.add(HyNeedsYouReason.TwoFactorRequired)
                }
            }
        }

        return when {
            captchaIndicator != null -> HyChallengeDetection(HyNeedsYouReason.CaptchaDetected, captchaIndicator, flags)
            twoFaIndicator != null -> HyChallengeDetection(HyNeedsYouReason.TwoFactorRequired, twoFaIndicator, flags)
            loginIndicator != null -> HyChallengeDetection(HyNeedsYouReason.LoginRequired, loginIndicator, flags)
            else -> null
        }
    }
}
