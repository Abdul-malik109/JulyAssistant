package com.july.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * High-confidence commands that are parsed without the language model.
 *
 * Alarms and timers are a fixed grammar and the model is the least reliable
 * part of that path (it has to do clock arithmetic), so we handle them here.
 * The model is still used for everything else.
 */
object LocalCommands {

    private val SET_ALARM = Regex(
        "\\b(set|create|put|make|add)\\b.*\\balarm\\b|\\balarm\\b.*\\b(for|at)\\b",
        RegexOption.IGNORE_CASE
    )
    private val SET_TIMER = Regex(
        "\\b(set|start|create|put|make)\\b.*\\btimer\\b|\\btimer\\b.*\\bfor\\b",
        RegexOption.IGNORE_CASE
    )

    /** Time like "11:30 am", "7.05pm", "6 am", "7 30 pm". */
    private val TWELVE_HOUR = Regex(
        "\\b(\\d{1,2})\\s*(?:[:.]\\s*(\\d{2})|\\s+(\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)",
        RegexOption.IGNORE_CASE
    )

    /** 24-hour style "at 18:45". */
    private val TWENTY_FOUR = Regex("\\b(\\d{1,2})\\s*[:.]\\s*(\\d{2})\\b")

    private val DURATION = Regex(
        "(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b",
        RegexOption.IGNORE_CASE
    )

    private val MORNING = Regex("\\b(morning|subah)\\b", RegexOption.IGNORE_CASE)
    private val EVENING = Regex("\\b(evening|night|tonight)\\b", RegexOption.IGNORE_CASE)

    /**
     * Returns a model-shaped response when the text is a confident alarm or
     * timer command, otherwise null so the normal pipeline runs.
     */
    fun parse(text: String): JSONObject? {
        val clean = text.lowercase().trim()
        return when {
            SET_ALARM.containsMatchIn(clean) -> alarm(clean)
            SET_TIMER.containsMatchIn(clean) -> timer(clean)
            else -> null
        }
    }

    private fun alarm(text: String): JSONObject? {
        val (hour, minute) = parseTime(text) ?: return null
        val label = when {
            text.contains("tomorrow") || text.contains("tmrw") -> "July alarm (tomorrow)"
            text.contains("work") -> "Work alarm"
            else -> "July alarm"
        }
        return response(
            "set_alarm",
            JSONObject()
                .put("hour", hour)
                .put("minute", minute)
                .put("label", label)
        )
    }

    private fun timer(text: String): JSONObject? {
        var totalSeconds = 0
        for (match in DURATION.findAll(text)) {
            val value = match.groupValues[1].toDoubleOrNull() ?: continue
            val unit = match.groupValues[2].lowercase()
            totalSeconds += when {
                unit.startsWith("h") -> (value * 3600).toInt()
                unit.startsWith("m") -> (value * 60).toInt()
                else -> value.toInt()
            }
        }
        if (totalSeconds !in 1..86_400) return null
        return response("set_timer", JSONObject().put("seconds", totalSeconds))
    }

    /** Returns 24-hour (hour, minute), or null when no usable time is present. */
    fun parseTime(text: String): Pair<Int, Int>? {
        TWELVE_HOUR.find(text)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toIntOrNull() ?: 0
            val pm = m.groupValues[4].lowercase().startsWith("p")
            if (hour !in 1..12 || minute !in 0..59) return@let
            hour = (hour % 12) + if (pm) 12 else 0
            return hour to minute
        }
        TWENTY_FOUR.find(text)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: return@let
            if (hour in 0..23 && minute in 0..59) return hour to minute
        }
        // "an alarm at 7 in the morning" / "alarm at 8 tonight"
        val bare = Regex("\\b(?:at|for)\\s+(\\d{1,2})(?:\\s*(?:o'?clock))?\\b", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        var hour = bare.groupValues[1].toIntOrNull() ?: return null
        if (hour !in 0..23) return null
        if (EVENING.containsMatchIn(text) && hour in 1..11) hour += 12
        else if (MORNING.containsMatchIn(text) && hour == 12) hour = 0
        return hour to 0
    }

    private fun response(name: String, args: JSONObject): JSONObject {
        val calls = JSONArray().put(
            JSONObject().put("name", name).put("arguments", args)
        )
        return JSONObject()
            .put("type", "call")
            .put("success", true)
            .put("confidence", 0.99)
            .put("function_calls", calls)
    }
}
