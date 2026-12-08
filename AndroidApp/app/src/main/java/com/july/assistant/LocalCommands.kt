package com.july.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * High-confidence commands that are parsed without the language model.
 *
 * Everyday actions (torch, apps, panels, media, volume, navigation, status)
 * have a small, fixed grammar. Parsing them here keeps them instant and working
 * even when every cloud provider is busy, while the model is still used for
 * everything that needs real understanding.
 *
 * Safety is unchanged: each result is a normal tool call, so it still passes
 * through [ActionPolicy] and the confirmation flow before anything happens.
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
     * Closing the assistant is different from interrupting a sentence. These
     * phrases must name July (or be an unambiguous goodbye) so "turn off the
     * torch" is never mistaken for "turn off July".
     */
    private val SHUTDOWN = Regex(
        "^\\s*(?:(?:please\\s+)?(?:stop|turn off|switch off|shut down|shutdown|" +
            "exit|quit|close)\\s+(?:july|julie|assistant|yourself)|" +
            "(?:july|julie|assistant)\\s+(?:stop|off|shut down|shutdown|exit|quit)|" +
            "(?:goodbye|bye|bye bye|go to sleep|sleep now)|" +
            "(?:நிறுத்து|போதும்)\\s+ஜூலை)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** Short phrases that stop the current reply but keep July listening. */
    private val INTERRUPT = Regex(
        "^\\s*(?:stop|stop talking|stop speaking|be quiet|quiet|silence|cancel|" +
            "shut up|never mind|நிறுத்து|போதும்)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    private val ON_WORD = Regex("\\b(on|enable|enable|activate|start|turn\\s+on|switch\\s+on)\\b", RegexOption.IGNORE_CASE)
    private val OFF_WORD = Regex("\\b(off|disable|deactivate|stop|turn\\s+off|switch\\s+off)\\b", RegexOption.IGNORE_CASE)
    private val TOGGLE_WORD = Regex("\\b(toggle|switch)\\b", RegexOption.IGNORE_CASE)

    private val TORCH = Regex("\\b(torch|flash\\s?light|flashlight)\\b", RegexOption.IGNORE_CASE)
    private val DND = Regex("\\b(dnd|do\\s+not\\s+disturb|silent\\s+mode|silent)\\b", RegexOption.IGNORE_CASE)
    private val SPEAKER = Regex("\\b(speaker\\s?phone|loud\\s?speaker|speaker)\\b", RegexOption.IGNORE_CASE)

    private val PANELS = listOf(
        Regex("\\bwi-?fi\\b", RegexOption.IGNORE_CASE) to "wifi",
        Regex("\\bbluetooth\\b", RegexOption.IGNORE_CASE) to "bluetooth",
        Regex("\\b(sound|volume)\\s+settings\\b", RegexOption.IGNORE_CASE) to "sound",
        Regex("\\b(music|media)\\s+volume\\b", RegexOption.IGNORE_CASE) to "sound"
    )

    private val MEDIA_TARGET =
        Regex("\\b(music|song|track|video|playback|audio)\\b", RegexOption.IGNORE_CASE)
    private val MEDIA_ACTION = Regex(
        "\\b(play|pause|resume|next|previous|skip|stop)\\b",
        RegexOption.IGNORE_CASE
    )

    /** Explicit "play <something>" requests that should reach a music app. */
    private val PLAY_QUERY = Regex(
        "^\\s*(?:please\\s+)?(?:play|put on|start playing)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** Voice Recorder handoff, matched without the language model. */
    private val RECORDER_STOP = Regex(
        "\\b(stop|end|finish|done)\\b.*\\b(record(?:ing|er)?|voice\\s*note|voice\\s*memo|dubbing)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_START = Regex(
        "\\b(?:turn on|start|open|launch|begin)\\b.*\\b(?:voice\\s*recorder|voice\\s*recording|" +
            "record(?:ing)?|dubbing|voice\\s*note|voice\\s*memo)\\b|" +
            "\\brecord\\s+my\\s+voice\\b|\\bstart\\s+recording\\b",
        RegexOption.IGNORE_CASE
    )

    private val MUSIC_APPS = Regex(
        "\\b(youtube\\s*music|youtube|spotify|echo\\s*music|echo|" +
            "jio\\s*saavn|jiosaavn|gaana|wynk|amazon\\s*music|apple\\s*music|" +
            "google\\s*play\\s*music|music)\\b",
        RegexOption.IGNORE_CASE
    )


    private val VOLUME_NUMBER = Regex(
        "(?:volume|sound)\\s*(?:to|at|=)?\\s*(\\d{1,3})\\s*%?",
        RegexOption.IGNORE_CASE
    )

    private val GO_HOME = Regex(
        "^\\s*(?:go\\s+home|home|home\\s+screen|go\\s+to\\s+(?:the\\s+)?home\\s+screen|press\\s+home)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val PRESS_BACK = Regex(
        "^\\s*(?:go\\s+back|press\\s+back|back)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val SCROLL_DOWN = Regex(
        "^\\s*(?:scroll\\s+down|scroll)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    private val NOTIFICATIONS = Regex(
        "\\b(notifications?|messages?)\\b.*\\b(read|any|new|check|show)\\b|" +
            "\\b(read|check|show)\\b.*\\bnotifications?\\b",
        RegexOption.IGNORE_CASE
    )
    private val READ_SCREEN = Regex(
        "\\b(read\\s+(?:the\\s+|this\\s+)?screen|what(?:'s| is)\\s+on\\s+(?:my|the)\\s+screen)\\b",
        RegexOption.IGNORE_CASE
    )

    private val OPEN_APP = Regex(
        "^\\s*(?:please\\s+)?(?:open|launch|start|run)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val CALL = Regex(
        "^\\s*(?:please\\s+)?(?:call|phone|dial|ring)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    /** A complex request must reach the model, not the app launcher. */
    private val COMPLEX = Regex(
        "\\b(and|then|search|find|message|send|" +
            "navigate|directions|play|download|share|forward)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isShutdown(text: String): Boolean = SHUTDOWN.matches(text.trim())

    fun isInterrupt(text: String): Boolean = INTERRUPT.matches(text.trim())

    /**
     * Returns a model-shaped response when the text is a confident basic
     * command, otherwise null so the normal pipeline runs.
     */
    fun parse(text: String): JSONObject? {
        val clean = text.lowercase().trim()
        if (clean.isEmpty()) return null
        return when {
            SET_ALARM.containsMatchIn(clean) -> alarm(clean)
            SET_TIMER.containsMatchIn(clean) -> timer(clean)
            RECORDER_STOP.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "stop")
            )
            RECORDER_START.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "start")
            )
            volume(clean) != null -> volume(clean)
            playMusic(clean) != null -> playMusic(clean)
            media(clean) != null -> media(clean)
            GO_HOME.matches(clean) -> response("go_home", JSONObject())
            PRESS_BACK.matches(clean) -> response("press_back", JSONObject())
            SCROLL_DOWN.matches(clean) -> response("scroll_down", JSONObject())
            status(clean) != null -> status(clean)
            NOTIFICATIONS.containsMatchIn(clean) -> response(
                "read_notifications", JSONObject().put("count", 3)
            )
            READ_SCREEN.containsMatchIn(clean) -> response("read_screen", JSONObject())
            call(clean) != null -> call(clean)
            system(clean) != null -> system(clean)
            openApp(clean) != null -> openApp(clean)
            else -> null
        }
    }

    /** "volume 40" / "mute" / "full volume". Relative changes stay with the model. */
    private fun volume(text: String): JSONObject? {
        if (Regex("\\b(up|down|increase|decrease|louder|quieter)\\b").containsMatchIn(text)) {
            return null
        }
        val level = when {
            Regex("\\bmute\\b").containsMatchIn(text) -> 0
            Regex("\\b(max|maximum|full)\\b.*\\bvolume\\b|\\bvolume\\b.*\\b(max|maximum|full)\\b")
                .containsMatchIn(text) -> 100
            else -> VOLUME_NUMBER.find(text)?.groupValues?.get(1)?.toIntOrNull()
        } ?: return null
        if (level !in 0..100) return null
        return response(
            "set_volume",
            JSONObject().put("level", level).put("stream", "music")
        )
    }

    private fun playMusic(text: String): JSONObject? {
        val raw = PLAY_QUERY.find(text)?.groupValues?.get(1)?.trim() ?: return null
        var query = raw
        var app: String? = null
        val appMatch = Regex(
            "\\s+(?:in|on)\\s+([a-z0-9 .]+)$",
            RegexOption.IGNORE_CASE
        ).find(query)
        if (appMatch != null) {
            val candidate = appMatch.groupValues[1].trim()
            if (MUSIC_APPS.containsMatchIn(candidate) && candidate.length <= 30) {
                app = candidate
                query = query.substring(0, appMatch.range.first).trim()
            }
        }
        query = query.trim('"', '\'', ' ', ',', '.')
        if (query.isEmpty() || query.length > 80) return null
        val control = setOf(
            "music", "song", "songs", "the music", "some music", "a song", "audio", "video",
            "pause", "resume", "next", "previous", "skip", "stop"
        )
        if (query in control) return null
        if (query.contains("http") || query.contains("search")) return null
        val args = JSONObject().put("query", query)
        if (!app.isNullOrBlank()) args.put("app", app)
        return response("play_music", args)
    }

    private fun media(text: String): JSONObject? {
        if (!MEDIA_TARGET.containsMatchIn(text)) return null
        val match = MEDIA_ACTION.find(text) ?: return null
        val action = when (match.groupValues[1].lowercase()) {
            "play", "resume" -> "play"
            "pause", "stop" -> "pause"
            "next", "skip" -> "next"
            "previous" -> "previous"
            else -> return null
        }
        // "play this video on YouTube" is better handled by the model/app.
        if (text.contains(" on ") || text.contains("search") || text.contains("http")) return null
        return response("media_control", JSONObject().put("action", action))
    }

    /** Torch, Do Not Disturb, speakerphone and quick-settings panels. */
    private fun system(text: String): JSONObject? {
        val target = when {
            TORCH.containsMatchIn(text) -> "flashlight"
            DND.containsMatchIn(text) -> "dnd"
            SPEAKER.containsMatchIn(text) -> "speaker"
            else -> panel(text)
        } ?: return null
        val action = desiredAction(text) ?: when (target) {
            "flashlight", "dnd", "speaker" -> "toggle"
            else -> "open"
        }
        if (target == "flashlight" && action == "open") {
            return response(
                "system_control",
                JSONObject().put("target", target).put("action", "toggle")
            )
        }
        return response(
            "system_control",
            JSONObject().put("target", target).put("action", action)
        )
    }

    private fun panel(text: String): String? {
        if (!Regex("\\b(open|show|settings|panel|turn|switch|enable|disable|connect)\\b")
                .containsMatchIn(text)
        ) return null
        for ((pattern, target) in PANELS) {
            if (pattern.containsMatchIn(text)) return target
        }
        return null
    }

    private fun desiredAction(text: String): String? = when {
        OFF_WORD.containsMatchIn(text) -> "off"
        ON_WORD.containsMatchIn(text) -> "on"
        TOGGLE_WORD.containsMatchIn(text) -> "toggle"
        else -> null
    }

    private fun status(text: String): JSONObject? {
        val field = when {
            Regex("\\b(charging|charge|charger|plugged)\\b").containsMatchIn(text) -> "charging"
            Regex("\\b(battery|batteries)\\b").containsMatchIn(text) -> "battery"
            Regex("\\b(storage|space|disk|free space)\\b").containsMatchIn(text) -> "storage"
            Regex("\\b(ram|memory)\\b").containsMatchIn(text) -> "ram"
            Regex("\\b(what time|the time|clock)\\b").containsMatchIn(text) -> "time"
            Regex("\\b(phone model|device model|what phone)\\b").containsMatchIn(text) -> "model"
            Regex("\\b(device status|phone status|status of (?:my|the) phone)\\b")
                .containsMatchIn(text) -> "status"
            else -> return null
        }
        return response("get_device_status", JSONObject().put("field", field))
    }

    private fun openApp(text: String): JSONObject? {
        val raw = OPEN_APP.find(text)?.groupValues?.get(1)?.trim() ?: return null
        if (COMPLEX.containsMatchIn(raw)) return null
        if (panel(text) != null) return null
        if (TORCH.containsMatchIn(raw) || DND.containsMatchIn(raw)) return null
        val app = raw
            .replace(Regex("^(?:the|my)\\s+"), "")
            .replace(Regex("\\s+(?:app|application)$"), "")
            .trim()
        if (app.isEmpty() || app.length > 40) return null
        return response("open_app", JSONObject().put("app_name", app))
    }

    private fun call(text: String): JSONObject? {
        // "ring volume", "phone torch" and similar are device commands, not calls.
        if (Regex("\\b(volume|wi-?fi|bluetooth|torch|settings|screen|status|battery|model)\\b")
                .containsMatchIn(text)
        ) return null
        val raw = CALL.find(text)?.groupValues?.get(1)?.trim() ?: return null
        if (COMPLEX.containsMatchIn(raw)) return null
        val name = raw
            .replace(Regex("^(?:the|my)\\s+"), "")
            .replace(Regex("\\s+on\\s+(?:the\\s+)?speaker(?:phone)?$"), "")
            .trim()
        if (name.isEmpty() || name.length > 60) return null
        return response("call_contact", JSONObject().put("name_or_number", name))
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
