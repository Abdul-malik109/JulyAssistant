package com.july.assistant

import org.json.JSONObject

/**
 * Pure Kotlin streaming line-by-line action parser (Freefall-style).
 *
 * Accepts arbitrary text chunks from a streaming Brain response, buffers
 * incomplete lines, and emits each parsed action as soon as its newline
 * arrives rather than waiting for the entire JSON payload.
 *
 * Supported line formats:
 *   {"name":"scroll_down","arguments":{}}
 *   {"tool":"press_back","args":{}}
 *   data: {"name":"go_home","arguments":{}}   (SSE prefix stripped)
 */
class StreamingActionParser {

    data class ParsedAction(val name: String, val args: JSONObject)

    private val buffer = StringBuilder()

    /** Feeds a new text chunk and returns every complete action decoded so far. */
    fun feed(chunk: String): List<ParsedAction> {
        if (chunk.isEmpty()) return emptyList()
        buffer.append(chunk)
        val emitted = mutableListOf<ParsedAction>()
        while (true) {
            val idx = buffer.indexOf('\n')
            if (idx < 0) break
            val line = buffer.substring(0, idx)
            buffer.delete(0, idx + 1)
            parseLine(line)?.let { emitted.add(it) }
        }
        return emitted
    }

    /** Flushes any trailing line without a newline at end-of-stream. */
    fun flush(): ParsedAction? {
        if (buffer.isEmpty()) return null
        val tail = buffer.toString()
        buffer.setLength(0)
        return parseLine(tail)
    }

    fun reset() {
        buffer.setLength(0)
    }

    companion object {
        fun parseLine(rawLine: String): ParsedAction? {
            var line = rawLine.trim()
            if (line.isEmpty()) return null
            if (line.startsWith("data:", ignoreCase = true)) {
                line = line.substringAfter(':').trim()
            }
            if (line == "[DONE]" || !line.startsWith("{") || !line.endsWith("}")) return null
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: return null
            val name = obj.optString("name").ifBlank { obj.optString("tool") }.trim()
            if (name.isEmpty()) return null
            val args = obj.optJSONObject("arguments")
                ?: obj.optJSONObject("args")
                ?: JSONObject()
            return ParsedAction(name, args)
        }
    }
}
