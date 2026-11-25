package com.july.assistant

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AuditEntry(val at: Long, val kind: String, val text: String)

/**
 * Local-only activity log. Nothing is uploaded anywhere.
 * The file is capped by the number of entries loaded at startup; old lines are
 * harmless but the UI only ever shows the newest [MAX] entries.
 */
object AuditLog {
    private const val MAX = 200
    private const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    private val _entries = MutableStateFlow<List<AuditEntry>>(emptyList())
    val entries: StateFlow<List<AuditEntry>> = _entries

    @Volatile
    private var file: File? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val fullFormat = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, "july_audit.log")
        file = f
        runCatching {
            if (f.exists()) {
                val cutoff = System.currentTimeMillis() - RETENTION_MS
                val kept = f.readLines().mapNotNull(::parse)
                    .filter { it.at >= cutoff }
                    .takeLast(MAX)
                _entries.value = kept
                // Rewrite once so the file does not grow for ever.
                f.writeText(kept.joinToString("") { "${it.at}|${it.kind}|${it.text}\n" })
            }
        }
    }

    fun add(kind: String, text: String) {
        val clean = text.replace(Regex("[\\r\\n]+"), " ").trim().take(300)
        if (clean.isEmpty()) return
        val entry = AuditEntry(System.currentTimeMillis(), kind, clean)
        _entries.value = (_entries.value + entry).takeLast(MAX)
        runCatching { file?.appendText("${entry.at}|${entry.kind}|${entry.text}\n") }
    }

    fun clear() {
        _entries.value = emptyList()
        runCatching { file?.writeText("") }
    }

    fun format(entry: AuditEntry): String =
        "${timeFormat.format(Date(entry.at))}  ${entry.kind}: ${entry.text}"

    /** Full transcript for the share sheet (manual export, nothing automatic). */
    fun exportText(): String {
        val list = _entries.value
        if (list.isEmpty()) return "(July has no saved history yet.)"
        return list.joinToString("\n") { entry ->
            "${fullFormat.format(Date(entry.at))}  ${entry.kind}: ${entry.text}"
        }
    }

    private fun parse(line: String): AuditEntry? {
        val parts = line.split("|", limit = 3)
        if (parts.size != 3) return null
        val at = parts[0].toLongOrNull() ?: return null
        return AuditEntry(at, parts[1], parts[2])
    }
}
