package com.july.assistant

/**
 * Pure node-matching helpers for Gemini's New chat control.
 *
 * Labels come from the on-device Gemini accessibility tree in
 * july_flight_log.jsonl: the top-bar control is a view with
 * contentDescription "New chat" (bounds [542,100][591,149]), and the drawer
 * toggle is "Open sidebar" ([46,100][95,149]). Gemini also exposes a
 * "New chat" row inside the opened navigation drawer. No unverified resource
 * IDs are assumed here.
 */
object GeminiNewChatUi {

    enum class Kind { DIRECT_NEW_CHAT, SIDEBAR_TOGGLE, NONE }

    data class NodeInfo(
        val viewIdResourceName: String = "",
        val text: String = "",
        val contentDescription: String = "",
        val className: String = "",
        val clickable: Boolean = false,
        val visible: Boolean = true,
        val editable: Boolean = false,
        val top: Int = 0,
        val bottom: Int = 0,
        val left: Int = 0,
        val right: Int = 0
    )

    data class Match(
        val index: Int,
        val kind: Kind,
        val label: String,
        val matchedBy: String
    )

    private val DIRECT_LABELS = listOf(
        "new chat",
        "new conversation",
        "start new chat",
        "start a new chat",
        "create new chat",
        "new chat in gemini"
    )

    private val SIDEBAR_LABELS = listOf(
        "open sidebar",
        "open navigation drawer",
        "open menu",
        "open drawer",
        "show sidebar",
        "show menu",
        "navigation menu",
        "toggle sidebar"
    )

    private fun normalize(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun compact(raw: String): String = normalize(raw).replace(" ", "")

    private fun labelsOf(node: NodeInfo): List<Pair<String, String>> = listOf(
        node.text to normalize(node.text),
        node.contentDescription to normalize(node.contentDescription)
    ).filter { it.second.isNotEmpty() }

    /** Classifies a single node from the accessibility tree. */
    fun classify(node: NodeInfo): Kind {
        if (!node.visible || node.editable) return Kind.NONE
        val cls = node.className.lowercase()
        if (cls.contains("edittext") || cls.contains("textfield")) return Kind.NONE
        for ((_, label) in labelsOf(node)) {
            val compactLabel = label.replace(" ", "")
            if (DIRECT_LABELS.any { compact(it) == compactLabel }) {
                return Kind.DIRECT_NEW_CHAT
            }
            if (label.contains("new chat") && !label.contains("search") &&
                !label.contains("history")
            ) {
                return Kind.DIRECT_NEW_CHAT
            }
        }
        for ((_, label) in labelsOf(node)) {
            if (SIDEBAR_LABELS.any { normalize(it) == label }) {
                return Kind.SIDEBAR_TOGGLE
            }
            if (label.contains("sidebar") || label.contains("navigation drawer") ||
                label == "menu button"
            ) {
                return Kind.SIDEBAR_TOGGLE
            }
        }
        return Kind.NONE
    }

    private fun score(node: NodeInfo, kind: Kind): Pair<Int, String>? {
        if (!node.visible || node.editable) return null
        val cls = node.className.lowercase()
        if (cls.contains("edittext") || cls.contains("textfield")) return null
        val labels = labelsOf(node)
        if (kind == Kind.DIRECT_NEW_CHAT) {
            for ((raw, label) in labels) {
                val compactLabel = label.replace(" ", "")
                if (DIRECT_LABELS.any { compact(it) == compactLabel }) {
                    return (100 + if (node.clickable) 6 else 0) to "label=${raw.trim()}"
                }
            }
            for ((raw, label) in labels) {
                if (label.contains("new chat") && !label.contains("search") &&
                    !label.contains("history")
                ) {
                    return (72 + if (node.clickable) 6 else 0) to "contains=${raw.trim()}"
                }
            }
            return null
        }
        if (kind == Kind.SIDEBAR_TOGGLE) {
            for ((raw, label) in labels) {
                if (SIDEBAR_LABELS.any { normalize(it) == label }) {
                    return (100 + if (node.clickable) 6 else 0) to "label=${raw.trim()}"
                }
                if (label.contains("sidebar") || label.contains("navigation drawer") ||
                    label == "menu button"
                ) {
                    return (72 + if (node.clickable) 6 else 0) to "contains=${raw.trim()}"
                }
            }
            return null
        }
        return null
    }

    /** Best matching node index for [kind], or null when none qualifies. */
    fun pick(nodes: List<NodeInfo>, kind: Kind): Match? {
        if (kind == Kind.NONE) return null
        var best: Match? = null
        var bestScore = -1
        nodes.forEachIndexed { index, node ->
            val scored = score(node, kind) ?: return@forEachIndexed
            val (points, by) = scored
            if (points > bestScore) {
                bestScore = points
                best = Match(index, kind, node.contentDescription.ifBlank { node.text }.trim(), by)
            }
        }
        return best
    }

    /** Convenience: direct New chat first, sidebar/drawer toggle only as fallback. */
    fun pickFirstAction(nodes: List<NodeInfo>): Match? =
        pick(nodes, Kind.DIRECT_NEW_CHAT) ?: pick(nodes, Kind.SIDEBAR_TOGGLE)
}
