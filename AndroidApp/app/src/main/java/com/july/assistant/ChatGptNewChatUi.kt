package com.july.assistant

/**
 * Pure node-matching helpers for ChatGPT's New chat control.
 *
 * ChatGPT ships two layouts: a direct compose/New chat button on the top bar,
 * and a drawer-first layout where the sidebar/menu button opens a drawer that
 * contains New chat. These helpers classify accessible nodes without Android
 * types so both layouts (and the fallback order) can be unit tested.
 */
object ChatGptNewChatUi {

    enum class Kind { DIRECT_NEW_CHAT, SIDEBAR_TOGGLE, NONE }

    data class NodeInfo(
        val viewIdResourceName: String = "",
        val text: String = "",
        val contentDescription: String = "",
        val className: String = "",
        val clickable: Boolean = false,
        val visible: Boolean = true,
        val editable: Boolean = false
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
        "start new conversation",
        "create new chat",
        "new thread",
        "compose"
    )

    private val SIDEBAR_LABELS = listOf(
        "open sidebar",
        "open navigation drawer",
        "open menu",
        "open drawer",
        "show sidebar",
        "show menu",
        "navigation menu",
        "toggle sidebar",
        "menu",
        "sidebar"
    )

    private fun normalize(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun compact(raw: String): String = normalize(raw).replace(" ", "")

    private fun idLooksDirect(id: String): Boolean {
        val low = id.lowercase()
        if (low.isEmpty()) return false
        return low.contains("new_chat") ||
            low.contains("newchat") ||
            low.contains("new_conversation") ||
            low.contains("newconversation") ||
            low.contains("start_chat") ||
            low.contains("compose") ||
            low.endsWith("/new")
    }

    private fun idLooksSidebar(id: String): Boolean {
        val low = id.lowercase()
        if (low.isEmpty()) return false
        if (idLooksDirect(low)) return false
        return low.contains("drawer") ||
            low.contains("sidebar") ||
            low.contains("navigation") ||
            low.contains("hamburger") ||
            low.contains("menu_button") ||
            low.contains("open_menu") ||
            low.contains("nav_menu") ||
            low.endsWith("/menu") ||
            low.endsWith(":id/menu")
    }

    /** Classifies a single node from the accessibility tree. */
    fun classify(node: NodeInfo): Kind {
        if (!node.visible || node.editable) return Kind.NONE
        val cls = node.className.lowercase()
        if (cls.contains("edittext") || cls.contains("textfield")) return Kind.NONE
        val id = node.viewIdResourceName
        val text = normalize(node.text)
        val desc = normalize(node.contentDescription)
        val labels = listOf(text, desc).filter { it.isNotEmpty() }

        if (idLooksDirect(id)) return Kind.DIRECT_NEW_CHAT
        for (label in labels) {
            val compactLabel = label.replace(" ", "")
            if (DIRECT_LABELS.any { compact(it) == compactLabel }) {
                return Kind.DIRECT_NEW_CHAT
            }
        }
        // A slightly longer label such as "New chat in ChatGPT" still counts,
        // unless it is clearly a search/history row.
        for (label in labels) {
            if (label.contains("new chat") && !label.contains("search") &&
                !label.contains("history")
            ) {
                return Kind.DIRECT_NEW_CHAT
            }
            if (label.contains("new conversation") && !label.contains("search")) {
                return Kind.DIRECT_NEW_CHAT
            }
        }

        if (idLooksSidebar(id)) return Kind.SIDEBAR_TOGGLE
        for (label in labels) {
            if (SIDEBAR_LABELS.any { normalize(it) == label }) return Kind.SIDEBAR_TOGGLE
            if (label.contains("sidebar") || label.contains("drawer") ||
                label.contains("navigation menu") || label == "open menu" ||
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
        val id = node.viewIdResourceName.lowercase()
        val text = normalize(node.text)
        val desc = normalize(node.contentDescription)
        val labels = listOf(text, desc).filter { it.isNotEmpty() }

        if (kind == Kind.DIRECT_NEW_CHAT) {
            if (idLooksDirect(id)) {
                return (90 + if (node.clickable) 6 else 0) to "viewId=$id"
            }
            for ((raw, label) in listOf(node.text to text, node.contentDescription to desc)) {
                if (label.isEmpty()) continue
                val compactLabel = label.replace(" ", "")
                if (DIRECT_LABELS.any { compact(it) == compactLabel }) {
                    return (100 + if (node.clickable) 6 else 0) to "label=${raw.trim()}"
                }
            }
            for ((raw, label) in listOf(node.text to text, node.contentDescription to desc)) {
                if (label.contains("new chat") && !label.contains("search") &&
                    !label.contains("history")
                ) {
                    return (70 + if (node.clickable) 6 else 0) to "contains=${raw.trim()}"
                }
                if (label.contains("new conversation") && !label.contains("search")) {
                    return (68 + if (node.clickable) 6 else 0) to "contains=${raw.trim()}"
                }
            }
            return null
        }

        if (kind == Kind.SIDEBAR_TOGGLE) {
            if (idLooksSidebar(id)) {
                return (90 + if (node.clickable) 6 else 0) to "viewId=$id"
            }
            for ((raw, label) in listOf(node.text to text, node.contentDescription to desc)) {
                if (SIDEBAR_LABELS.any { normalize(it) == label }) {
                    return (100 + if (node.clickable) 6 else 0) to "label=${raw.trim()}"
                }
                if (label.contains("sidebar") || label.contains("drawer") ||
                    label.contains("navigation menu") || label == "open menu" ||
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
                best = Match(index, kind, node.text.ifBlank { node.contentDescription }.trim(), by)
            }
        }
        return best
    }

    /** Convenience: direct button first, sidebar/menu toggle only as fallback. */
    fun pickFirstAction(nodes: List<NodeInfo>): Match? =
        pick(nodes, Kind.DIRECT_NEW_CHAT) ?: pick(nodes, Kind.SIDEBAR_TOGGLE)
}
