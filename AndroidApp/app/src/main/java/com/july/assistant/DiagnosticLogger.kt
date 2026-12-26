package com.july.assistant

/**
 * Diagnostic hook retained for call-site compatibility only.
 *
 * July intentionally does not persist diagnostic logs, screen trees, failure
 * reports or manual snapshots. Every recording method is a no-op and no key,
 * auth header, password, OTP, HTTP body or raw screen text is written to disk.
 * The pure redaction helpers remain available for tests and defensive use.
 */
object DiagnosticLogger {

    /** One interactive accessibility node. Kept as the type returned by the service. */
    data class Node(
        val index: Int,
        val className: String,
        val viewId: String?,
        val text: String,
        val contentDescription: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val checked: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val parentClickable: Boolean,
        val password: Boolean = false
    )

    /** Per-command correlation object. Retained only for source compatibility. */
    class CommandContext(
        val commandId: String,
        val correlationId: String,
        var commandText: String,
        var sttEngine: String,
        @Volatile var foregroundPackage: String?,
        var activity: String? = null,
        var routed: Boolean = false,
        var handler: String? = null,
        var provider: String? = null,
        var model: String? = null,
        var toolName: String? = null,
        var toolArgs: String? = null
    ) {
        val steps: MutableList<String> = mutableListOf()
        var lastSpoken: String = ""
    }

    @Volatile
    var current: CommandContext? = null
        private set

    @Suppress("UNUSED_PARAMETER")
    fun beginCommand(
        commandText: String,
        sttEngine: String,
        foregroundPackage: String?,
        activity: String? = null,
        audio: Map<String, Any?> = emptyMap()
    ): CommandContext? {
        current = null
        return null
    }

    @Suppress("UNUSED_PARAMETER")
    fun routeLocal(ctx: CommandContext?, toolName: String, args: org.json.JSONObject?) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun routeBrain(
        ctx: CommandContext?,
        provider: String,
        model: String,
        toolName: String,
        args: org.json.JSONObject?
    ) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun routeOnDevice(ctx: CommandContext?, toolName: String, args: org.json.JSONObject?) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun uiTree(ctx: CommandContext?, phase: String, nodes: List<Node>) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun action(
        ctx: CommandContext?,
        kind: String,
        target: String = "",
        matched: Boolean = false,
        reason: String = "",
        x: Float? = null,
        y: Float? = null
    ) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun spoken(ctx: CommandContext?, text: String) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun outcome(
        ctx: CommandContext?,
        result: String,
        spoken: String = "",
        error: String = ""
    ) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun failure(
        ctx: CommandContext?,
        result: String,
        nodes: List<Node>,
        spoken: String = "",
        error: String = ""
    ) = Unit

    // ------------------------------------------------------------------ privacy helpers

    private val KEY_PATTERNS = listOf(
        Regex("""(?i)\b(gsk_|sk-ant-|sk-proj-|sk-or-|sk-|ts_|AIza)[A-Za-z0-9_\-]{10,}"""),
        Regex("""(?i)Bearer\s+[A-Za-z0-9._\-]+"""),
        Regex("""(?i)["']?(api[_-]?key|xi-api-key|x-api-key|access[_-]?token|refresh[_-]?token|token|secret|password|authorization)["']?\s*[:=]\s*["']?[^"',\s}]+"""),
        Regex("""(?i)(xi-api-key|x-api-key)\s*:\s*[^\s,;]+""")
    )

    /** Removes API keys/tokens/passwords from a string. */
    fun redact(text: String?): String {
        var out = text ?: return ""
        if (out.isBlank()) return ""
        for (pattern in KEY_PATTERNS) {
            out = pattern.replace(out) { match ->
                val prefix = match.groupValues.getOrNull(1).orEmpty()
                when {
                    prefix.isNotEmpty() && match.value.startsWith(prefix, ignoreCase = true) ->
                        prefix + "[redacted]"
                    else -> "[redacted]"
                }
            }
        }
        return out
    }

    /** True for banking, UPI, payment and protected apps. */
    fun isProtectedPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return ActionPolicy.isSensitivePackage(pkg) || ProtectedApps.isProtected(pkg)
    }

    /** Suppresses all user text on protected or password screens. */
    fun safeText(pkg: String?, text: String?, isPassword: Boolean = false): String {
        if (text.isNullOrBlank()) return ""
        if (isPassword || isProtectedPackage(pkg)) return "[redacted]"
        return redact(text)
    }
}
