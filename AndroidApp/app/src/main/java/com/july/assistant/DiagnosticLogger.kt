package com.july.assistant

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Structured, local-only flight recorder for real-device debugging.
 *
 * Everything is written as JSON-lines to
 * `getExternalFilesDir("logs")/july_flight_log.jsonl`, which can be pulled with
 * `pull_july_logs.ps1`. The log rotates at 2 MB so a 4 GB phone never fills up.
 *
 * Privacy: when the foreground package is a bank/UPI/payment app (ActionPolicy
 * or ProtectedApps) or the screen has a password field, spoken text, typed text
 * and node labels are replaced with "[redacted]". API keys and tokens are
 * redacted everywhere else too.
 */
object DiagnosticLogger {
    private const val TAG = "JulyDiag"
    private const val JSONL = "july_flight_log.jsonl"
    private const val ROTATED = "july_flight_log.1.jsonl"
    private const val FAILURE = "last_failure_report.md"
    private const val MANUAL = "manual_snapshot.md"

    const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_NODES = 120

    private val lock = Any()
    private val sequence = AtomicLong(0)
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
    private val markdownStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile
    private var logsDir: File? = null

    @Volatile
    var current: CommandContext? = null
        private set

    /** One interactive accessibility node, flattened for the log. */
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

    /** Per-command correlation. Steps accumulate until the outcome is written. */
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

    // ------------------------------------------------------------------ lifecycle

    fun init(context: Context) {
        val app = context.applicationContext
        val dir = app.getExternalFilesDir("logs")
            ?: File(app.filesDir, "logs")
        init(dir)
    }

    /** Used by unit tests and by [init]. */
    fun init(dir: File) {
        runCatching {
            dir.mkdirs()
            logsDir = dir
        }.onFailure { Log.w(TAG, "Cannot prepare diagnostic folder", it) }
    }

    fun resetForTest() {
        logsDir = null
        current = null
    }

    fun logFileForTest(): File? = logsDir?.let { File(it, JSONL) }

    // ------------------------------------------------------------------ command context

    fun beginCommand(
        commandText: String,
        sttEngine: String,
        foregroundPackage: String?,
        activity: String? = null,
        audio: Map<String, Any?> = emptyMap()
    ): CommandContext {
        val now = System.currentTimeMillis()
        val id = "cmd-${now}-${sequence.incrementAndGet()}"
        val ctx = CommandContext(
            commandId = id,
            correlationId = id,
            commandText = commandText,
            sttEngine = sttEngine,
            foregroundPackage = foregroundPackage,
            activity = activity
        )
        current = ctx
        val record = JSONObject()
            .put("type", "INPUT")
            .put("text", safeText(foregroundPackage, commandText))
            .put("sttEngine", sttEngine)
            .put("foregroundPackage", foregroundPackage.orEmpty())
            .put("activity", activity.orEmpty())
            .put("suppressed", isProtectedPackage(foregroundPackage))
        val audioJson = JSONObject()
        audio.forEach { (k, v) -> audioJson.put(k, v ?: JSONObject.NULL) }
        record.put("audio", audioJson)
        append(ctx, record)
        return ctx
    }

    fun routeLocal(ctx: CommandContext?, toolName: String, args: JSONObject?) {
        route(ctx, "local", "LocalCommands", "0 tokens", toolName, args)
    }

    fun routeBrain(
        ctx: CommandContext?,
        provider: String,
        model: String,
        toolName: String,
        args: JSONObject?
    ) {
        route(ctx, "brain", provider, model, toolName, args)
    }

    fun routeOnDevice(ctx: CommandContext?, toolName: String, args: JSONObject?) {
        route(ctx, "fallback", "Cloud Brain unavailable", "no model", toolName, args)
    }

    private fun route(
        ctx: CommandContext?,
        handler: String,
        provider: String,
        model: String,
        toolName: String,
        args: JSONObject?
    ) {
        val c = ctx ?: return
        if (c.routed) return
        c.routed = true
        c.handler = handler
        c.provider = provider
        c.model = model
        c.toolName = toolName
        val safeArgs = safeText(c.foregroundPackage, args?.toString().orEmpty())
        c.toolArgs = safeArgs
        val record = JSONObject()
            .put("type", "ROUTE")
            .put("handler", handler)
            .put("provider", provider)
            .put("model", model)
            .put("tool", toolName)
            .put("arguments", safeArgs)
            .put("zeroToken", handler == "local")
        append(c, record)
    }

    fun uiTree(ctx: CommandContext?, phase: String, nodes: List<Node>) {
        val c = ctx ?: return
        val record = JSONObject()
            .put("type", phase)
            .put("foregroundPackage", c.foregroundPackage.orEmpty())
            .put("suppressed", isProtectedPackage(c.foregroundPackage))
            .put("nodes", nodesToJson(c.foregroundPackage, nodes))
        append(c, record)
    }

    fun action(
        ctx: CommandContext?,
        kind: String,
        target: String = "",
        matched: Boolean = false,
        reason: String = "",
        x: Float? = null,
        y: Float? = null
    ) {
        val c = ctx ?: return
        val detail = buildString {
            append(kind)
            if (target.isNotBlank()) append(" · ").append(target)
            if (x != null && y != null) append(" @ (").append(x.toInt()).append(", ").append(y.toInt()).append(')')
            append(if (matched) " · matched" else " · no match")
            if (reason.isNotBlank()) append(" · ").append(reason)
        }
        c.steps.add(timestamp() + " " + detail)
        val record = JSONObject()
            .put("type", "ACTION_STEP")
            .put("kind", kind)
            .put("target", safeText(c.foregroundPackage, target))
            .put("matched", matched)
            .put("reason", safeText(c.foregroundPackage, reason))
        if (x != null) record.put("x", x.toDouble())
        if (y != null) record.put("y", y.toDouble())
        append(c, record)
    }

    fun spoken(ctx: CommandContext?, text: String) {
        val c = ctx ?: return
        c.lastSpoken = text
        val record = JSONObject()
            .put("type", "TTS")
            .put("text", safeText(c.foregroundPackage, text))
        append(c, record)
    }

    fun outcome(
        ctx: CommandContext?,
        result: String,
        spoken: String = "",
        error: String = ""
    ) {
        val c = ctx ?: return
        val record = JSONObject()
            .put("type", "OUTCOME")
            .put("result", result)
            .put("spoken", safeText(c.foregroundPackage, spoken.ifBlank { c.lastSpoken }))
        if (error.isNotBlank()) record.put("error", safeText(c.foregroundPackage, error))
        append(c, record)
    }

    /**
     * Writes the OUTCOME line and a standalone Markdown report with the full
     * interactive tree, so an AI agent can debug the exact OEM screen.
     */
    fun failure(
        ctx: CommandContext?,
        result: String,
        nodes: List<Node>,
        spoken: String = "",
        error: String = ""
    ) {
        val c = ctx ?: return
        outcome(c, result, spoken, error)
        runCatching {
            val dir = logsDir ?: return@runCatching
            File(dir, FAILURE).writeText(
                buildReport(
                    title = "July Failure Report",
                    ctx = c,
                    result = result,
                    spoken = spoken.ifBlank { c.lastSpoken },
                    error = error,
                    nodes = nodes
                )
            )
        }.onFailure { Log.w(TAG, "Cannot write failure report", it) }
    }

    /** Writes `manual_snapshot.md` for the on-demand "save debug log" flow. */
    fun writeManualSnapshot(
        context: Context,
        nodes: List<Node>,
        foregroundPackage: String?,
        note: String = "Manual snapshot"
    ): File? {
        init(context)
        val dir = logsDir ?: return null
        val ctx = CommandContext(
            commandId = "manual-${System.currentTimeMillis()}-${sequence.incrementAndGet()}",
            correlationId = "manual",
            commandText = note,
            sttEngine = "n/a",
            foregroundPackage = foregroundPackage
        )
        val file = File(dir, MANUAL)
        runCatching {
            file.writeText(
                buildReport(
                    title = "July Manual Screen Snapshot",
                    ctx = ctx,
                    result = "MANUAL",
                    spoken = "",
                    error = "",
                    nodes = nodes
                )
            )
        }.onFailure { Log.w(TAG, "Cannot write manual snapshot", it) }
        return file.takeIf { it.exists() }
    }

    fun readManualSnapshot(context: Context): String {
        val dir = context.getExternalFilesDir("logs") ?: return ""
        return runCatching { File(dir, MANUAL).readText() }.getOrDefault("")
    }

    // ------------------------------------------------------------------ privacy

    private val KEY_PATTERNS = listOf(
        Regex("""(?i)\b(gsk_|sk-ant-|sk-proj-|sk-or-|sk-|ts_|AIza)[A-Za-z0-9_\-]{10,}"""),
        Regex("""(?i)Bearer\s+[A-Za-z0-9._\-]+"""),
        Regex(
            """(?i)["']?(api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|authorization)["']?\s*[:=]\s*["']?[^"',\s}]+"""
        )
    )

    /** Removes API keys/tokens/passwords from any string before it is stored. */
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

    /** True for banking, UPI, payment and password/secret screens. */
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

    // ------------------------------------------------------------------ JSONL IO

    private fun append(ctx: CommandContext, payload: JSONObject) {
        val dir = logsDir ?: return
        runCatching {
            payload.put("ts", timestampIso())
            payload.put("commandId", ctx.commandId)
            payload.put("correlationId", ctx.correlationId)
            appendLine(File(dir, JSONL), payload.toString())
        }.onFailure { Log.w(TAG, "Cannot append diagnostic record", it) }
    }

    /** Public for tests: writes one raw JSON line, rotating at [MAX_BYTES]. */
    fun appendForTest(line: String) {
        val dir = logsDir ?: return
        appendLine(File(dir, JSONL), line)
    }

    private fun appendLine(file: File, line: String) {
        synchronized(lock) {
            val entry = (line + "\n").toByteArray(Charsets.UTF_8)
            if (needsRotation(file.length(), entry.size)) {
                val rotated = File(file.parentFile, ROTATED)
                runCatching {
                    if (rotated.exists()) rotated.delete()
                    file.renameTo(rotated)
                }
            }
            runCatching { file.appendBytes(entry) }
        }
    }

    /** Pure helper so rotation can be unit-tested. */
    fun needsRotation(currentBytes: Long, entryBytes: Int, maxBytes: Long = MAX_BYTES.toLong()): Boolean =
        currentBytes > 0 && currentBytes + entryBytes > maxBytes

    private fun timestampIso(): String = synchronized(stamp) { stamp.format(Date()) }

    private fun timestamp(): String = synchronized(markdownStamp) { markdownStamp.format(Date()) }

    // ------------------------------------------------------------------ rendering

    private fun nodesToJson(pkg: String?, nodes: List<Node>): JSONArray {
        val arr = JSONArray()
        val protected = isProtectedPackage(pkg)
        nodes.take(MAX_NODES).forEach { n ->
            val hide = protected || n.password
            val o = JSONObject()
                .put("index", n.index)
                .put("className", n.className)
                .put("viewIdResourceName", n.viewId.orEmpty())
                .put("text", if (hide) "[redacted]" else redact(n.text))
                .put("contentDescription", if (hide) "[redacted]" else redact(n.contentDescription))
                .put("bounds", JSONArray().put(n.left).put(n.top).put(n.right).put(n.bottom))
                .put("isClickable", n.clickable)
                .put("isChecked", n.checked)
                .put("isEditable", n.editable)
                .put("isScrollable", n.scrollable)
                .put("parentClickable", n.parentClickable)
            arr.put(o)
        }
        return arr
    }

    private fun buildReport(
        title: String,
        ctx: CommandContext,
        result: String,
        spoken: String,
        error: String,
        nodes: List<Node>
    ): String = buildString {
        val pkg = ctx.foregroundPackage
        append("# ").append(title).append("\n\n")
        append("- **Time:** ").append(timestamp()).append('\n')
        append("- **Command ID:** `").append(ctx.commandId).append("`\n")
        append("- **Correlation ID:** `").append(ctx.correlationId).append("`\n")
        append("- **Result:** `").append(result).append("`\n")
        append("- **Foreground package:** `").append(pkg.orEmpty()).append("`\n")
        append("- **Activity:** `").append(ctx.activity.orEmpty()).append("`\n")
        append("- **STT engine:** ").append(ctx.sttEngine).append('\n')
        append("- **Route:** ").append(ctx.handler.orEmpty())
        append(" / ").append(ctx.provider.orEmpty())
        if (ctx.model.orEmpty().isNotBlank()) append(" (").append(ctx.model).append(')')
        append('\n')
        append("- **Tool:** `").append(ctx.toolName.orEmpty()).append("`\n")
        append("- **Arguments:** `").append(safeText(pkg, ctx.toolArgs)).append("`\n")
        append("- **Command:** ")
        if (isProtectedPackage(pkg)) append("[redacted: protected app]")
        else append(redact(ctx.commandText))
        append("\n")
        append("- **Spoken reply:** ").append(safeText(pkg, spoken)).append('\n')
        if (error.isNotBlank()) append("- **Error:** `").append(safeText(pkg, error)).append("`\n")
        append('\n')

        append("## Steps July tried\n\n")
        if (ctx.steps.isEmpty()) {
            append("_No action steps were recorded before the failure._\n")
        } else {
            ctx.steps.forEach { append("- ").append(safeText(pkg, it)).append('\n') }
        }
        append('\n')

        append("## Interactive screen tree\n\n")
        if (nodes.isEmpty()) {
            append("_No accessible nodes were visible._\n")
        } else {
            append("| # | class | viewId | text | contentDescription | bounds | clickable | checked | editable | scrollable | parentClickable |\n")
            append("|---|---|---|---|---|---|---|---|---|---|---|\n")
            val hide = isProtectedPackage(pkg)
            nodes.take(MAX_NODES).forEachIndexed { i, n ->
                val text = if (hide || n.password) "[redacted]" else escapeCell(redact(n.text))
                val desc = if (hide || n.password) "[redacted]" else escapeCell(redact(n.contentDescription))
                append("| ").append(i)
                    .append(" | ").append(escapeCell(n.className))
                    .append(" | ").append(escapeCell(n.viewId.orEmpty()))
                    .append(" | ").append(text)
                    .append(" | ").append(desc)
                    .append(" | [").append(n.left).append(',').append(n.top)
                    .append(',').append(n.right).append(',').append(n.bottom).append(']')
                    .append(" | ").append(n.clickable)
                    .append(" | ").append(n.checked)
                    .append(" | ").append(n.editable)
                    .append(" | ").append(n.scrollable)
                    .append(" | ").append(n.parentClickable)
                    .append(" |\n")
            }
        }
    }

    private fun escapeCell(value: String): String =
        value.replace("|", "\\|").replace("\n", " ").take(300)
}
