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

    /** "open new chat in chatgpt and find X" must stay one AI request. */
    private val CHATGPT_NEW_CHAT = Regex(
        "^(?:please\\s+)?(?:open|start|begin|create|make|launch)\\s+" +
            "(?:a\\s+|the\\s+)?(?:new|fresh|another)\\s+chat\\s+" +
            "(?:(?:in|on|with|inside)\\s+)?(?:chatgpt|chat\\s*gpt|gpt)\\b.*$|" +
            "^(?:please\\s+)?(?:a\\s+)?(?:new|fresh|another)\\s+chat\\s+" +
            "(?:in|on|with|inside)\\s+(?:chatgpt|chat\\s*gpt|gpt)\\b.*$|" +
            "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:chatgpt|chat\\s*gpt|gpt)\\s+and\\s+" +
            "(?:start|open|create|begin)\\s+(?:a\\s+|the\\s+)?(?:new|fresh|another)\\s+chat\\b.*$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Gemini / bare new-chat compound phrases must stay one AI request:
     * "open a new chat in gemini and search X", "new chat in gemini X",
     * "open a new chat and search X". Splitting here turned the tail into a
     * separate Google/Chrome web search command.
     */
    private val GEMINI_NEW_CHAT = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:open|start|begin|create|make|launch)\\s+(?:a\\s+|the\\s+)?(?:new|fresh|another)\\s+chat\\s+" +
            "(?:(?:in|on|with|inside)\\s+)?(?:gemini|google\\s+bard|bard)\\b.*|" +
            "(?:a\\s+)?(?:new|fresh|another)\\s+chat\\s+(?:in|on|with|inside)\\s+" +
            "(?:gemini|google\\s+bard|bard)\\b.*|" +
            "(?:open|start|begin|create|make|launch)\\s+(?:a\\s+|the\\s+)?(?:new|fresh|another)\\s+chat\\s+" +
            "and\\s+(?:search|find|ask|explain|tell\\s+me|look\\s+up)\\b.*" +
            ")$",
        RegexOption.IGNORE_CASE
    )

    /** "go to <channel> [on youtube] and play the latest video [from X]" is one command. */
    private val YOUTUBE_CHANNEL_RECENT = Regex(
        "^(?:please\\s+)?(?:open|go\\s+to|show(?:\\s+me)?|take\\s+me\\s+to)\\s+.+?" +
            "(?:\\s+channel)?(?:\\s+(?:in|on)\\s+youtube)?" +
            "\\s+and(?:\\s+then)?\\s+(?:play|watch|open|start)\\s+(?:the\\s+)?(?:most\\s+)?" +
            "(?:recent|latest|newest|last|new)\\s+video" +
            "(?:\\s+(?:from|of|on|in|by)\\s+.+?)?\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** "open <app> and search ..." / "... and open messages" is one request. */
    private val BATCH3_APP_OPEN = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?" +
            "(?:instagram|insta|facebook|messenger|chrome|google|google\\s+app|browser|" +
            "play\\s*store|google\\s+play\\s*store|swiggy|zomato)\\b",
        RegexOption.IGNORE_CASE
    )
    private val BATCH3_TAIL = Regex(
        "^(?:and\\s+)?(?:search|find|look\\s+for|look\\s+up)\\b|" +
            "\\b(?:open|show|check|read|view)\\s+(?:the\\s+|my\\s+)?" +
            "(?:messages?|chats?|dms?|direct\\s+messages?|inbox)\\b",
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
        if (CHATGPT_NEW_CHAT.matches(raw)) return listOf(raw)
        if (GEMINI_NEW_CHAT.matches(raw)) return listOf(raw)
        val parts = raw.split(SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return listOf(raw)

        // Batch 3: social/browser/store/food open + in-app search or messages
        // is a single request; splitting would lose the search target.
        if (BATCH3_APP_OPEN.containsMatchIn(parts.first()) &&
            parts.drop(1).any { BATCH3_TAIL.containsMatchIn(it) }
        ) return listOf(raw)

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
