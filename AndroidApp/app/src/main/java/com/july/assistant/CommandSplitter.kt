package com.july.assistant

/**
 * Splits one long spoken sentence into a short chain of commands.
 *
 * "go to WhatsApp then click Krishna then send him …"
 *   → ["go to WhatsApp", "click Krishna", "send him …"]
 *
 * "message Krishna saying I will be late and tired"
 *   → left alone, because "tired" is not a command.
 */
object CommandSplitter {

    private const val MAX_STEPS = 4

    private val SPLIT = Regex(
        "\\s*(?:,\\s*)?(?:and\\s+then|after\\s+that|then|and)\\s+",
        RegexOption.IGNORE_CASE
    )

    private val VERB = Regex(
        "^\\s*(?:please\\s+|can\\s+you\\s+|could\\s+you\\s+)?" +
            "(open|launch|start|go\\s+to|click|tap|type|send|message|text|call|dial|" +
            "search|play|read|answer|decline|set|scroll|pause|resume|next|previous|" +
            "stop|turn|show|find|switch|filter)\\b",
        RegexOption.IGNORE_CASE
    )

    private val AI_APP_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+" +
            "(?:the\\s+)?(?:chatgpt|chat\\s*gpt|gemini|google\\s+bard|claude|perplexity|" +
            "copilot|deepseek)\\b",
        RegexOption.IGNORE_CASE
    )

    private val AI_ASK = Regex(
        "^(?:please\\s+)?(?:and\\s+)?(?:search|ask|find|look\\s+up|query|prompt|type)\\b",
        RegexOption.IGNORE_CASE
    )

    /** "go to <channel> on youtube and play the latest video" is one command. */
    private val YOUTUBE_CHANNEL_RECENT = Regex(
        "^(?:please\\s+)?(?:open|go\\s+to|show(?:\\s+me)?|take\\s+me\\s+to)\\s+.+?" +
            "(?:\\s+channel)?\\s+(?:in|on)\\s+youtube\\s+(?:and\\s+then\\s+|and\\s+)?" +
            "(?:play|watch|open|start)\\s+(?:the\\s+)?(?:most\\s+)?" +
            "(?:recent|latest|newest|last|new)\\s+video\\b.*$",
        RegexOption.IGNORE_CASE
    )

    fun split(text: String): List<String> {
        val raw = text.trim()
        if (raw.isEmpty()) return listOf(raw)
        // "open camera and start recording" / "open front camera and start
        // recording" must stay one camera_control command. Splitting would run
        // control_voice_recorder(choose_source) on top of the camera.
        if (LocalCommands.keepCameraUtteranceWhole(raw)) return listOf(raw)
        // "go to <channel> on youtube and play the latest video" must stay one
        // youtube_channel request; splitting turns the tail into a bogus
        // channel named "the".
        if (YOUTUBE_CHANNEL_RECENT.matches(raw)) return listOf(raw)
        val parts = raw.split(SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return listOf(raw)

        // "open ChatGPT and search algorithms" must stay one request so it can
        // route to search_in_app instead of a Google web search.
        if (AI_APP_OPEN.containsMatchIn(parts.first()) &&
            parts.drop(1).any { AI_ASK.containsMatchIn(it) }
        ) return listOf(raw)

        // Only split when every extra part starts with a command verb. This
        // keeps message bodies intact ("late and tired" stays one message).
        val firstLooksLikeCommand = VERB.containsMatchIn(parts.first())
        val restLookLikeCommands = parts.drop(1).all { VERB.containsMatchIn(it) }
        if (!firstLooksLikeCommand || !restLookLikeCommands) return listOf(raw)

        return parts.take(MAX_STEPS)
    }
}
