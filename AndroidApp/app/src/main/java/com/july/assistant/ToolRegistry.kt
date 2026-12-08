package com.july.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Single source of truth for the tools July can call.
 *
 * Add a tool here and implement it in AssistantService.executeAction(). The Groq
 * schema and the on-device Needle schema are generated from this list, so they can
 * never drift apart again.
 */
data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JSONObject,
    val baseRisk: Risk,
    val local: Boolean = true
)

object ToolRegistry {

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun tool(
        name: String,
        description: String,
        risk: Risk = Risk.AUTO,
        required: List<String> = emptyList(),
        local: Boolean = true,
        vararg properties: Pair<String, JSONObject>
    ): ToolSpec {
        val props = JSONObject()
        properties.forEach { (key, value) -> props.put(key, value) }
        val params = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("required", JSONArray(required))
        return ToolSpec(name, description, params, risk, local)
    }

    val ALL: List<ToolSpec> = listOf(
        tool(
            "open_app",
            "Launch any installed app by name. Examples: WhatsApp, Instagram, YouTube, Chrome, Camera, Settings.",
            required = listOf("app_name"),
            properties = arrayOf("app_name" to prop("string", "App name as spoken"))
        ),
        tool(
            "click_text",
            "Tap a contact, chat, button or visible text on the current screen.",
            required = listOf("text"),
            properties = arrayOf("text" to prop("string", "Exact text to tap"))
        ),
        tool(
            "type_text",
            "Type text into the currently focused text field on the current screen.",
            required = listOf("text"),
            properties = arrayOf("text" to prop("string", "Text to type"))
        ),
        tool(
            "send_whatsapp_message",
            "Send a WhatsApp text message to a contact. Use for commands like 'message Krishna on WhatsApp saying I will be late'.",
            risk = Risk.CONFIRM,
            required = listOf("contact", "message"),
            properties = arrayOf(
                "contact" to prop("string", "Contact or chat name"),
                "message" to prop("string", "The exact message to send")
            )
        ),
        tool(
            "call_contact",
            "Phone a contact by name or phone number.",
            risk = Risk.CONFIRM,
            required = listOf("name_or_number"),
            properties = arrayOf("name_or_number" to prop("string", "Contact name or number"))
        ),
        tool(
            "answer_call",
            "Answer the incoming phone call. Optionally turn on the speakerphone.",
            properties = arrayOf(
                "speaker" to prop("boolean", "True to put the answered call on speaker")
            )
        ),
        tool(
            "decline_call",
            "Decline or end the current phone call.",
            properties = emptyArray()
        ),
        tool(
            "web_search",
            "Open a Google search for a query.",
            required = listOf("query"),
            properties = arrayOf("query" to prop("string", "What to search for"))
        ),
        tool(
            "search_in_app",
            "Open an app and search inside it. Use for 'open Instagram and search for wallpapers'.",
            required = listOf("app_name", "query"),
            properties = arrayOf(
                "app_name" to prop("string", "App to open, e.g. Instagram or YouTube"),
                "query" to prop("string", "What to search for inside the app")
            )
        ),
        tool(
            "set_alarm",
            "Set an alarm for a time of day. Use 24-hour hours and minutes.",
            required = listOf("hour", "minute"),
            properties = arrayOf(
                "hour" to prop("integer", "Hour 0-23"),
                "minute" to prop("integer", "Minute 0-59"),
                "label" to prop("string", "Optional alarm label")
            )
        ),
        tool(
            "set_timer",
            "Start a countdown timer.",
            required = listOf("seconds"),
            properties = arrayOf(
                "seconds" to prop("integer", "Timer length in seconds"),
                "label" to prop("string", "Optional timer label")
            )
        ),
        tool(
            "media_control",
            "Control music or video playback: play, pause, next, previous or stop. Optionally name the app to open first.",
            required = listOf("action"),
            properties = arrayOf(
                "action" to prop("string", "One of: play, pause, next, previous, stop"),
                "app" to prop("string", "Optional app to open first, e.g. Spotify or YouTube Music")
            )
        ),
        tool(
            "set_volume",
            "Change the phone volume. Level is 0 to 100 percent.",
            required = listOf("level"),
            properties = arrayOf(
                "level" to prop("integer", "Volume percentage 0-100"),
                "stream" to prop("string", "One of: music, ring, alarm, call")
            )
        ),
        tool(
            "read_notifications",
            "Read out recent notifications that are safe to speak. Codes, passwords and banking alerts are skipped.",
            properties = arrayOf(
                "count" to prop("integer", "How many notifications to read, default 3")
            )
        ),
        tool(
            "send_message",
            "Send a message through any messaging app: WhatsApp, SMS/Messages, Instagram, Telegram or another installed app.",
            risk = Risk.CONFIRM,
            required = listOf("app", "contact", "message"),
            properties = arrayOf(
                "app" to prop("string", "App name, e.g. WhatsApp, Instagram, Telegram or SMS"),
                "contact" to prop("string", "Contact or chat name exactly as spoken"),
                "message" to prop("string", "The exact message to send")
            )
        ),
        tool(
            "ask_user",
            "Ask the user one short question when a required detail is missing. Use instead of guessing.",
            required = listOf("question"),
            properties = arrayOf(
                "question" to prop("string", "A short question to speak aloud")
            )
        ),
        tool(
            "open_url",
            "Open an http or https link, for example a form shared in a chat group.",
            required = listOf("url"),
            properties = arrayOf("url" to prop("string", "Full http(s) link"))
        ),
        tool(
            "read_form",
            "Look at the form on the current screen and report which fields it has.",
            properties = emptyArray()
        ),
        tool(
            "fill_form",
            "Fill the visible form from a saved profile. Values never leave the phone.",
            properties = arrayOf(
                "profile" to prop("string", "Profile label to use, or empty to ask")
            )
        ),
        tool(
            "submit_form",
            "Submit the current form. The app always asks the user to confirm first.",
            risk = Risk.CONFIRM,
            properties = emptyArray()
        ),
        tool(
            "send_sms",
            "Send a text message (SMS) to a contact. Use for 'text Krishna saying I am late'.",
            risk = Risk.CONFIRM,
            required = listOf("contact", "message"),
            properties = arrayOf(
                "contact" to prop("string", "Contact name or phone number"),
                "message" to prop("string", "The exact message to send")
            )
        ),
        tool(
            "read_sms",
            "Read the newest text messages aloud. One-time codes and bank messages are always skipped.",
            properties = arrayOf(
                "count" to prop("integer", "How many messages to read, default 2")
            )
        ),
        tool(
            "create_calendar_event",
            "Add an event to the phone calendar. Times use 24-hour hours and minutes.",
            required = listOf("title"),
            properties = arrayOf(
                "title" to prop("string", "Event title"),
                "hour" to prop("integer", "Start hour 0-23"),
                "minute" to prop("integer", "Start minute 0-59"),
                "day" to prop("string", "today or tomorrow"),
                "duration_minutes" to prop("integer", "Length in minutes, default 60")
            )
        ),
        tool(
            "navigate_to",
            "Open maps navigation to a place or address.",
            required = listOf("destination"),
            properties = arrayOf(
                "destination" to prop("string", "Place or address to navigate to")
            )
        ),
        tool(
            "system_control",
            "Open a quick settings panel, or switch Do Not Disturb / the flashlight.",
            required = listOf("target"),
            properties = arrayOf(
                "target" to prop("string", "One of: wifi, bluetooth, dnd, flashlight, sound, speaker"),
                "action" to prop("string", "on, off, toggle or open; default open")
            )
        ),
        tool(
            "clear_recent_apps",
            "Open the recent-apps overview and clear or close every recent app. Runs immediately.",
            risk = Risk.AUTO,
            properties = emptyArray()
        ),
        tool(
            "get_device_status",
            "Answer battery, charging, storage, RAM, time or phone-model questions directly without opening Settings.",
            properties = arrayOf(
                "field" to prop(
                    "string",
                    "Optional: battery, charging, storage, ram, time, model or status"
                )
            )
        ),
        tool(
            "youtube_search",
            "Search YouTube for a query.",
            required = listOf("query"),
            properties = arrayOf("query" to prop("string", "What to search for"))
        ),
        tool(
            "read_screen",
            "Read the visible text on the current screen aloud.",
            properties = arrayOf("max_lines" to prop("integer", "How many lines to read, default 5"))
        ),
        tool(
            "look_at_screen_or_camera",
            "Look at the phone screen or the camera and answer a question about what is visible. " +
                "Use for 'what am I holding?', 'read this', 'what is on my screen?', 'describe this'. " +
                "Never used on banking, payment or password screens.",
            required = listOf("source", "question"),
            properties = arrayOf(
                "source" to prop("string", "Either screen or camera"),
                "question" to prop("string", "What to answer about the image")
            )
        ),
        tool(
            "open_search_result",
            "Open a search result on the current screen. Provide index (1 = first) or a domain/title target such as unsplash.",
            risk = Risk.CONFIRM,
            required = listOf("index"),
            properties = arrayOf(
                "index" to prop("integer", "Result number starting at 1"),
                "target" to prop("string", "Optional domain or title, e.g. unsplash.com")
            )
        ),
        tool(
            "press_back",
            "Press the Android back button.",
            properties = emptyArray()
        ),
        tool(
            "go_home",
            "Go to the phone home screen.",
            properties = emptyArray()
        ),
        tool(
            "scroll_down",
            "Scroll the current screen down one page.",
            properties = emptyArray()
        ),
        tool(
            "control_voice_recorder",
            "Start or stop the phone's Voice Recorder app. July pauses its own microphone " +
                "while an external recording runs and resumes afterwards. Use for 'start voice " +
                "recording', 'record my voice' or 'stop recording'.",
            required = listOf("action"),
            properties = arrayOf(
                "action" to prop("string", "Either start or stop")
            )
        ),
        tool(
            "play_music",
            "Play a song, album or artist. When no app is named, uses the configured default " +
                "music app (Echo Music by default). When an app is named, plays there instead.",
            required = listOf("query"),
            properties = arrayOf(
                "query" to prop("string", "Song, artist or playlist to play"),
                "app" to prop("string", "Optional app name, e.g. YouTube, Spotify or Echo Music")
            )
        ),
        tool(
            "switch_google_account",
            "Switch the Google account used by Google Drive by opening the Drive profile menu " +
                "and tapping the matching name or email.",
            required = listOf("account_hint"),
            properties = arrayOf(
                "account_hint" to prop("string", "Account name or email fragment to switch to")
            )
        ),
        tool(
            "drive_search_and_share",
            "Search Google Drive for a file and open its share sheet. Can make the file viewable " +
                "by anyone with the link and send the copied link to a WhatsApp contact. Making a " +
                "file public always needs the user's spoken confirmation first.",
            risk = Risk.AUTO,
            required = listOf("query"),
            properties = arrayOf(
                "query" to prop("string", "File name or search phrase"),
                "make_public" to prop("boolean", "True to allow anyone with the link"),
                "whatsapp_contact" to prop("string", "Optional WhatsApp contact to send the link to")
            )
        )
    )

    private val byName: Map<String, ToolSpec> = ALL.associateBy { it.name }

    fun get(name: String): ToolSpec? = byName[name]

    fun exists(name: String): Boolean = byName.containsKey(name)

    /**
     * Tools that are useful for almost any command, so a filtered prompt still
     * has a safe general-purpose fallback. `ask_user` is always present.
     */
    private val BASE = listOf(
        "ask_user", "open_app", "click_text", "type_text",
        "press_back", "go_home", "scroll_down", "read_screen",
        "look_at_screen_or_camera"
    )

    /**
     * Keyword groups used to shrink the tool schema to what a command can
     * plausibly need. Sending 25 tools on every turn wastes context and makes
     * small models pick the wrong one; this keeps the subset around 10–14.
     */
    private val GROUPS: List<Pair<Regex, List<String>>> = listOf(
        Regex(
            "\\b(message|whatsapp|text|sms|send|tell|telegram|instagram|insta|" +
                "signal|messenger|chat|reply|forward|anuppu|அனுப்பு)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("send_message", "send_whatsapp_message", "send_sms"),
        Regex(
            "\\b(call|dial|phone|ring|answer|decline|hang up|கால்)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("call_contact", "answer_call", "decline_call"),
        Regex(
            "\\b(play|pause|resume|next|previous|song|music|spotify|volume|mute)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("media_control", "set_volume", "youtube_search", "play_music"),
        Regex(
            "\\b(record|recording|recorder|voice note|voice memo|dub|dubbing)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("control_voice_recorder"),
        Regex(
            "\\b(drive|google drive|account|share|link|public|upload|document|file)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("switch_google_account", "drive_search_and_share"),
        Regex(
            "\\b(alarm|timer|remind|wake|snooze|minutes?|seconds?|மணி)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("set_alarm", "set_timer"),
        Regex(
            "\\b(calendar|event|meeting|appointment|schedule|reminder)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("create_calendar_event"),
        Regex(
            "\\b(navigate|navigation|direction|directions|map|maps|route|" +
                "take me|petrol|fuel|atm)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("navigate_to"),
        Regex(
            "\\b(search|google|look up|lookup|find|youtube|result)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("web_search", "youtube_search", "open_search_result", "search_in_app"),
        Regex(
            "\\b(form|fill|apply|application|submit|register|admission|" +
                "details|profile)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf(
            "open_url", "read_form", "fill_form", "submit_form"
        ),
        Regex(
            "\\b(notification|notifications|unread|notify)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("read_notifications"),
        Regex(
            "\\b(read|inbox|messages?)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("read_sms"),
        Regex(
            "\\b(torch|flashlight|wifi|wi-fi|bluetooth|dnd|do not disturb|" +
                "airplane|brightness|turn on|turn off|switch)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("system_control"),
        Regex(
            "\\b(recent apps|recents|recent tasks|clear all|close all|clear apps)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("clear_recent_apps"),
        Regex(
            "\\b(battery|charge|charging|storage|space|ram|memory|phone model|" +
                "device status|status|time|date)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("get_device_status"),
        Regex(
            "\\b(best|suggest|recommend|which one|which is better)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("read_screen", "open_search_result"),
        Regex(
            "\\b(look|see|watch|view|show|camera|photo|picture|screen|visible|" +
                "holding|describe|recognize|recognise|பார்|படம்)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("look_at_screen_or_camera", "read_screen"),
        Regex(
            "\\b(open|launch|start|app)\\b",
            RegexOption.IGNORE_CASE
        ) to listOf("open_app")
    )

    /** The relevant tools for [command], always including `ask_user`. */
    fun subsetFor(command: String): List<ToolSpec> {
        val names = LinkedHashSet<String>(BASE)
        for ((pattern, group) in GROUPS) {
            if (pattern.containsMatchIn(command)) names.addAll(group)
        }
        return names.mapNotNull { byName[it] }
    }

    /** OpenAI/Groq style tool schema. */
    fun groqJson(): JSONArray = groqJsonFrom(ALL)

    /** Tool schema limited to what [command] needs. */
    fun groqJsonFor(command: String): JSONArray = groqJsonFrom(subsetFor(command))

    private fun groqJsonFrom(specs: List<ToolSpec>): JSONArray {
        val arr = JSONArray()
        specs.forEach { spec ->
            arr.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("parameters", spec.parameters)
                    )
            )
        }
        return arr
    }

    /** Needle's statically-declared tool schema. */
    fun needleJson(onlyCore: Boolean = false): String {
        val arr = JSONArray()
        ALL.filter { it.local }
            .filter { !onlyCore || it.name in CORE }
            .forEach { spec ->
                arr.put(
                    JSONObject()
                        .put("name", spec.name)
                        .put("description", spec.description)
                        .put("parameters", spec.parameters)
                )
            }
        return arr.toString()
    }

    /** Needle schema for one command, so small prompts stay fast. */
    fun needleJsonFor(command: String): String {
        val arr = JSONArray()
        subsetFor(command).filter { it.local }.forEach { spec ->
            arr.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("parameters", spec.parameters)
            )
        }
        return arr.toString()
    }

    private val CORE = setOf("open_app", "click_text", "type_text", "send_whatsapp_message")
}
