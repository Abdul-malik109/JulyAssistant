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

    /** "play the recent video from VJ Siddhu Vlogs" / "latest video of X". */
    private val RECENT_VIDEO_REQUEST = Regex(
        "\\b(?:recent|latest|newest)\\s+videos?\\b",
        RegexOption.IGNORE_CASE
    )

    /** Explicit "play <something>" requests that should reach a music app. */
    private val PLAY_QUERY = Regex(
        "^\\s*(?:please\\s+)?(?:play|put on|start playing)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** "play my playlist", "play the gym playlist", "play songs from Road Trip". */
    private val PLAY_PLAYLIST = Regex(
        "\\bplay\\b.*\\bplaylists?\\b|\\bplay\\b.*\\bfrom\\b.*\\bplaylist\\b",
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
    /**
     * Any explicit camera mention wins over the generic recorder/choose-source
     * rules. It is evaluated before every "start recording" pattern.
     */
    private val CAMERA_HINT = Regex(
        "\\b(?:camera|cam|camcorder|selfie|rear\\s+camera|back\\s+camera|front\\s+camera)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Camera + recording/video/photo/lens phrases must stay one command even
     * when spoken with "and" ("open camera and start recording"). Checked
     * before CommandSplitter splits an utterance into chained steps.
     */
    private val CAMERA_WORD = Regex(
        "\\b(?:camera|camcorder|selfie)\\b",
        RegexOption.IGNORE_CASE
    )
    private val CAMERA_TOGETHER_DETAIL = Regex(
        "\\b(?:record(?:ing)?|video|photo|picture|capture|front|rear|back)\\b",
        RegexOption.IGNORE_CASE
    )

    /** Pre-split guard shared with [CommandSplitter]. */
    fun keepCameraUtteranceWhole(text: String): Boolean =
        CAMERA_WORD.containsMatchIn(text) && CAMERA_TOGETHER_DETAIL.containsMatchIn(text)

    /** A generic "start a recording" with no medium: ask recorder vs camera. */
    private val GENERIC_RECORD = Regex(
        "^\\s*(?:please\\s+)?(?:start|begin)\\s+(?:a\\s+|the\\s+)?recording\\s*[.!]?$|" +
            "^\\s*(?:please\\s+)?record\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_VOICE = Regex(
        "\\b(?:voice|audio|sound|recorder|voice\\s*notes?|voice\\s*memos?|dubbing)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_VIDEO = Regex(
        "\\b(?:record(?:ing)?|capture)\\b.*\\b(?:video|camera|camcorder)\\b|" +
            "\\b(?:video|camera|camcorder)\\b.*\\b(?:record(?:ing)?|capture)\\b|" +
            "\\b(?:record|capture)\\s+(?:a\\s+|the\\s+)?video\\b",
        RegexOption.IGNORE_CASE
    )
    /** "play my last recording" belongs to the recorder, never the music app. */
    private val RECORDER_PLAY = Regex(
        "\\b(?:play|resume|listen\\s+to|hear)\\b.*\\b(?:recent|last|latest|saved|my)\\b.*" +
            "\\b(?:record(?:ing)?s?|voice\\s*notes?|voice\\s*memos?|dubbing)\\b|" +
            "\\b(?:play|resume)\\b.*\\b(?:record(?:ing)?|voice\\s*notes?|voice\\s*memos?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_PAUSE = Regex(
        "\\b(?:pause|hold)\\b.*\\b(?:record(?:ing)?|recorder|voice\\s*notes?|voice\\s*memos?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_RESUME = Regex(
        "\\b(?:resume|continue|unpause)\\b.*\\b(?:record(?:ing)?|recorder|voice\\s*notes?|voice\\s*memos?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_SAVE = Regex(
        "\\b(?:save|store|keep)\\b.*\\b(?:record(?:ing)?|recorder|voice\\s*notes?|voice\\s*memos?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_LIST = Regex(
        "\\b(?:show|list|open|view|see)\\b.*\\b(?:recordings?|saved\\s+recordings?|voice\\s*notes?)\\b|" +
            "\\b(?:my|saved)\\s+recordings?\\b",
        RegexOption.IGNORE_CASE
    )
    private val SHARE_LOCAL_FILE = Regex(
        "\\b(?:share|forward)\\b.+\\b(?:to|with)\\b.+\\b(?:on|via|through)?\\s*whatsapp\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_DELETE = Regex(
        "\\b(?:delete|remove|erase|trash)\\b.*\\b(?:record(?:ing)?|recordings?|voice\\s*notes?|voice\\s*memos?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_DELETE_ALL = Regex(
        "\\b(?:delete|remove|erase|clear|trash)\\b\\s+(?:all|every)\\b.*" +
            "\\b(?:record(?:ing)?|recordings?|voice\\s*notes?|voice\\s*memos?)\\b|" +
            "\\b(?:delete|clear|remove)\\s+(?:all|every)\\s+recordings?\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_CATEGORY = Regex(
        "\\b(?:create|make|add|new|select|show|open|switch\\s+to)\\b.*\\bcategor(?:y|ies)\\b|" +
            "\\bcategor(?:y|ies)\\b.*\\b(?:create|make|add|new|select|show|open)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RECORDER_FAVORITE = Regex(
        "\\b(?:favorite|favourite|star|bookmark)\\b.*\\b(?:record(?:ing)?|recordings?|voice\\s*notes?|voice\\s*memos?)\\b|" +
            "\\b(?:favorite|favourite|star)\\s+(?:the\\s+)?recording\\b",
        RegexOption.IGNORE_CASE
    )

    private val DISMISS_TIMER = Regex(
        "\\b(?:dismiss|cancel|stop|turn\\s+off|kill|end|silence)\\b.*\\btimer\\b|" +
            "\\btimer\\b.*\\b(?:dismiss|cancel|stop|off|snooze)\\b",
        RegexOption.IGNORE_CASE
    )
    private val SCROLL_UP = Regex(
        "^\\s*(?:scroll\\s+up|go\\s+up|page\\s+up|scroll\\s+back\\s+up)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    /** "delete the alarm named July alarm" / "delete all alarms". */
    private val DELETE_ALARM = Regex(
        "\\b(?:delete|remove|erase|clear|trash|drop)\\b.*\\balarms?\\b",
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

    // ---- Quick Settings / hardware phrases (deterministic, 0 tokens) ----
    private val SCREENSHOT = Regex(
        "\\b(?:take|capture|grab|snap|save)\\b.*\\bscreenshot\\b|^\\s*screenshot\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val QR_SCAN = Regex(
        "\\b(?:scan|open|launch|show|start)\\b.*\\bqr\\b|\\bqr\\s*(?:code|scanner)\\b",
        RegexOption.IGNORE_CASE
    )
    private val BRIGHTNESS = Regex(
        "\\b(?:screen\\s+)?brightness\\b|\\bdim\\s+(?:the\\s+)?screen\\b|" +
            "\\b(?:screen|display)\\s+brighter\\b|\\bbrighter\\s+screen\\b",
        RegexOption.IGNORE_CASE
    )
    private val AUDIO_MODE = Regex(
        "\\b(?:put|switch|set|turn|go|phone)\\b[^.]*\\b(?:on\\s+)?(?:vibrate|vibration|silent|mute|muted)\\b|" +
            "\\b(?:put|switch|set|turn|go|phone)\\b[^.]*\\b(?:on\\s+)?ring(?:er)?\\b|" +
            "\\b(?:vibrate|vibration|silent|mute|ring|ringer|normal)\\s+mode\\b",
        RegexOption.IGNORE_CASE
    )
    private val WIFI_CONNECT = Regex(
        "\\b(?:connect|join)\\b(?:\\s+(?:me|us))?\\s+(?:to\\s+)?(?:my\\s+|the\\s+|our\\s+)?" +
            "(.+?)\\s+(?:wi-?fi|network)\\b",
        RegexOption.IGNORE_CASE
    )
    private val WIFI_TOGGLE = Regex(
        "\\b(?:turn\\s+on|turn\\s+off|switch\\s+on|switch\\s+off|enable|disable)\\b.*\\bwi-?fi\\b|" +
            "\\bwi-?fi\\b.*\\b(?:on|off)\\b",
        RegexOption.IGNORE_CASE
    )
    private val WIFI_DISCONNECT = Regex(
        "\\b(?:disconnect|leave|drop|forget)\\b.*\\bwi-?fi\\b|" +
            "\\bwi-?fi\\b.*\\b(?:disconnect|disconnected)\\b",
        RegexOption.IGNORE_CASE
    )
    private val HOTSPOT = Regex("\\b(hotspot|tethering|tether)\\b", RegexOption.IGNORE_CASE)
    private val LOCATION_CMD = Regex(
        "\\b(?:turn\\s+on|turn\\s+off|switch\\s+on|switch\\s+off|enable|disable|toggle)\\b" +
            ".*\\b(?:location|gps)\\b|\\b(?:location|gps)\\b.*\\b(?:on|off)\\b",
        RegexOption.IGNORE_CASE
    )
    private val DARK_MODE = Regex(
        "\\b(dark\\s*(?:mode|theme)|night\\s*mode)\\b", RegexOption.IGNORE_CASE
    )
    private val BATTERY_SAVER = Regex(
        "\\b(battery\\s*saver|power\\s*sav(?:er|ing)(?:\\s*mode)?)\\b", RegexOption.IGNORE_CASE
    )
    private val AIRPLANE = Regex(
        "\\b(airplane|flight)\\s*mode\\b", RegexOption.IGNORE_CASE
    )
    private val MOBILE_DATA = Regex(
        "\\b(mobile\\s*data|cellular\\s*data)\\b", RegexOption.IGNORE_CASE
    )
    private val AUTO_ROTATE = Regex(
        "\\b(auto\\s*[- ]?rotate|rotation\\s*lock|portrait\\s*lock|auto\\s*rotation)\\b",
        RegexOption.IGNORE_CASE
    )
    private val NFC = Regex("\\bnfc\\b", RegexOption.IGNORE_CASE)
    private val NIGHT_LIGHT = Regex(
        "\\b(night\\s*light|eye\\s*comfort|blue\\s*light\\s*filter)\\b", RegexOption.IGNORE_CASE
    )
    private val SCREEN_TIMEOUT = Regex(
        "\\b(screen|display)\\s*timeout\\b|\\bscreen\\s*off\\s*(?:after|timeout)\\b",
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
    private val REPEAT_AGAIN = Regex(
        "^\\s*(?:again|do\\s+that\\s+again|repeat\\s+that|one\\s+more\\s+time)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val LITTLE_MORE = Regex(
        "^\\s*(?:a\\s+little\\s+more|little\\s+more|a\\s+bit\\s+more|more)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val CLONE_VOICE = Regex(
        "^\\s*(?:please\\s+)?(?:clone\\s+(?:my\\s+)?voice|record\\s+(?:a\\s+)?new\\s+voice|add\\s+(?:a\\s+)?voice)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val LIST_VOICES = Regex(
        "^\\s*(?:list\\s+(?:my\\s+)?voices|which\\s+voice\\s+is\\s+active|what\\s+voices\\s+do\\s+i\\s+have)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val SWITCH_VOICE = Regex(
        "^\\s*(?:please\\s+)?(?:switch\\s+voice\\s+to|use\\s+voice|reply\\s+in)\\s+(.+?)(?:\\s+voice)?\\s*[.!]?$",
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
    private val FILTER_TAB_SWITCH = Regex(
        "^\\s*(?:please\\s+)?(?:switch\\s+to|go\\s+to|show(?:\\s+me)?|open\\s+the)\\s+" +
            "(images|videos|news|shopping|books|maps)\\s*(?:tab|section|results|page)?\\s*[.!]?$|" +
            "^\\s*(images|videos|news|shopping)\\s+(?:tab|section|results)\\s*[.!]?$",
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

    /** "attend the call", "answer on speaker", "pick up". */
    private val CALL_ATTEND = Regex(
        "\\b(?:attend|answer|accept|pick\\s*up|take)\\b.*\\b(?:call|phone)\\b|" +
            "\\banswer\\b.*\\bspeaker(?:phone)?\\b|" +
            "^\\s*(?:attend|answer|accept|pick\\s*up)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** "cut the call", "decline", "reject", "hang up". */
    private val CALL_DECLINE = Regex(
        "\\b(?:cut|decline|reject|end|disconnect|hang\\s*up)\\b.*\\b(?:call|phone)\\b|" +
            "^\\s*(?:hang\\s*up|cut|decline|reject)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /**
     * "mute the call", "silence the call", "mute ringtone", "stop ringing".
     * This is the power-button behaviour: neither answer nor decline.
     */
    private val CALL_SILENCE = Regex(
        "\\b(?:mute|silence|silent)\\b.*\\b(?:call|ring(?:ing|tone)?|ringer|phone)\\b|" +
            "\\b(?:mute|silence|silent)\\s+(?:the\\s+)?ringtone\\b|" +
            "\\bstop\\s+(?:the\\s+)?ring(?:ing|tone)?\\b",
        RegexOption.IGNORE_CASE
    )

    private val CALL_SPEAKER = Regex(
        "\\b(?:on\\s+(?:the\\s+)?)?(?:speaker\\s?phone|loud\\s?speaker|speaker)\\b",
        RegexOption.IGNORE_CASE
    )

    /** "check my gmail", "any unread mail", "summarise my inbox". */
    private val GMAIL_UNREAD = Regex(
        "\\b(?:check|read|open|show|summari[sz]e|scan|any|how many)\\b[^.]*" +
            "\\b(?:unread|inbox|gmail|mails?|emails?)\\b|" +
            "\\b(?:unread|new)\\s+(?:mails?|emails?)\\b",
        RegexOption.IGNORE_CASE
    )

    /** "what is from Kumar?", "any mail from Kumar", "what is from Jia from Unstop". */
    private val GMAIL_FROM = Regex(
        "\\b(?:what(?:'s| is| are)|anything|any\\s+(?:mail|email)s?|mails?|emails?)\\b" +
            "[^.]*?\\bfrom\\s+(.+?)\\s*[.!?]?$",
        RegexOption.IGNORE_CASE
    )

    /** Calendar add/modify/delete. Mentioning the app by name is not enough. */
    private val CALENDAR_WORD = Regex(
        "\\b(?:calendar|event|appointment)\\b", RegexOption.IGNORE_CASE
    )
    private val CAL_CREATE = Regex(
        "\\b(?:add|create|schedule|put|set|make|new)\\b", RegexOption.IGNORE_CASE
    )
    private val CAL_MODIFY = Regex(
        "\\b(?:modify|change|move|reschedule|update|rename|edit)\\b", RegexOption.IGNORE_CASE
    )
    private val CAL_DELETE = Regex(
        "\\b(?:delete|remove|cancel|erase|trash)\\b", RegexOption.IGNORE_CASE
    )
    private val CAL_DATE = Regex(
        "\\b(?:day\\s+after\\s+tomorrow|tomorrow|tmrw|today|" +
            "next\\s+(?:sunday|monday|tuesday|wednesday|thursday|friday|saturday)|" +
            "(?:january|jan|february|feb|march|mar|april|apr|may|june|jun|july|jul|" +
            "august|aug|september|sep|october|oct|november|nov|december|dec)\\.?\\s+\\d{1,2}" +
            "(?:st|nd|rd|th)?|\\d{4}-\\d{1,2}-\\d{1,2})\\b",
        RegexOption.IGNORE_CASE
    )
    private val CAL_TIME = Regex(
        "\\b(?:at\\s+|by\\s+|around\\s+)?(\\d{1,2}(?:\\s*[:.]\\s*\\d{2})?\\s*(?:a\\.?m\\.?|p\\.?m\\.?)|" +
            "\\d{1,2}\\s*o'?clock)\\b",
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
            timerDelete(clean) != null -> timerDelete(clean)!!
            DISMISS_TIMER.containsMatchIn(clean) -> response("dismiss_timer", JSONObject())
            DELETE_ALARM.containsMatchIn(clean) && !SET_ALARM.containsMatchIn(clean) ->
                deleteAlarm(clean)
            SET_ALARM.containsMatchIn(clean) -> alarm(clean)
            SET_TIMER.containsMatchIn(clean) -> timer(clean)
            // Camera first: never let "camera" fall through to the generic
            // "Voice Recorder or Camera?" / control_voice_recorder rules.
            CAMERA_HINT.containsMatchIn(clean) || cameraCommand(clean) != null ->
                cameraCommand(clean)
                    ?: response("camera_control", JSONObject().put("action", "open"))
            GENERIC_RECORD.matches(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "choose_source")
            )
            RECORDER_VIDEO.containsMatchIn(clean) && !RECORDER_VOICE.containsMatchIn(clean) ->
                response("open_app", JSONObject().put("app_name", "Camera"))
            RECORDER_RESUME.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "resume")
            )
            RECORDER_PLAY.containsMatchIn(clean) -> recorder("play_recent", clean)
            RECORDER_SAVE.containsMatchIn(clean) -> recorder("save", clean)
            RECORDER_LIST.containsMatchIn(clean) -> recorder("list", clean)
            RECORDER_DELETE_ALL.containsMatchIn(clean) -> response(
                "control_voice_recorder",
                JSONObject().put("action", "delete_all").put("delete_all", true)
            )
            RECORDER_CATEGORY.containsMatchIn(clean) -> recorderCategory(clean)
            RECORDER_DELETE.containsMatchIn(clean) -> recorder("delete", clean)
            RECORDER_FAVORITE.containsMatchIn(clean) -> recorder("favorite", clean)
            RECORDER_PAUSE.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "pause")
            )
            RECORDER_STOP.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "stop")
            )
            RECORDER_START.containsMatchIn(clean) -> response(
                "control_voice_recorder", JSONObject().put("action", "start")
            )
            clearRecentApp(clean) != null -> clearRecentApp(clean)!!
            shareLocalFile(clean) != null -> shareLocalFile(clean)!!
            whatsappCommand(clean) != null -> whatsappCommand(clean)!!
            quickControl(clean) != null -> quickControl(clean)!!
            callControl(clean) != null -> callControl(clean)!!
            gmailCommand(clean) != null -> gmailCommand(clean)!!
            volume(clean) != null -> volume(clean)
            // Recent/latest/newest video from a channel is a YouTube channel
            // flow, never Echo Music or generic media control.
            youtubeChannel(clean) != null -> youtubeChannel(clean)!!
            playlist(clean) != null -> playlist(clean)!!
            playMusic(clean) != null -> playMusic(clean)
            media(clean) != null -> media(clean)
            GO_HOME.matches(clean) -> response("go_home", JSONObject())
            PRESS_BACK.matches(clean) -> response("press_back", JSONObject())
            SCROLL_DOWN.matches(clean) -> response("scroll_down", JSONObject())
            SCROLL_UP.matches(clean) -> response("scroll_up", JSONObject())
            REPEAT_AGAIN.matches(clean) -> response("repeat_last", JSONObject())
            LITTLE_MORE.matches(clean) -> response("continue_more", JSONObject())
            CLONE_VOICE.matches(clean) -> response("open_voice_library", JSONObject().put("mode", "clone"))
            LIST_VOICES.matches(clean) -> response("list_voices", JSONObject())
            SWITCH_VOICE.find(clean) != null -> {
                val voiceName = SWITCH_VOICE.find(clean)!!.groupValues[1].trim()
                response("switch_voice", JSONObject().put("voice_name", voiceName))
            }
            status(clean) != null -> status(clean)
            NOTIFICATIONS.containsMatchIn(clean) -> response(
                "read_notifications", JSONObject().put("count", 3)
            )
            READ_SCREEN.containsMatchIn(clean) -> response("read_screen", JSONObject())
            filterTab(clean) != null -> filterTab(clean)
            call(clean) != null -> call(clean)
            system(clean) != null -> system(clean)
            calendarCommand(clean) != null -> calendarCommand(clean)!!
            aiAppSearch(clean) != null -> aiAppSearch(clean)!!
            galleryCommand(clean) != null -> galleryCommand(clean)!!
            openApp(clean) != null -> openApp(clean)
            else -> null
        }
    }

    /** WhatsApp chat open, voice/video call, and message-buffer edits. */
    private fun whatsappCommand(text: String): JSONObject? {
        val request = WhatsAppCommand.parse(text) ?: return null
        if (request.action == WhatsAppCommand.Action.MESSAGE) {
            // A bare "also add ..." must not hijack grocery lists. It is only
            // routed when it clearly refers to a WhatsApp message buffer.
            val namesBuffer = Regex(
                "\\b(?:that|this|the)\\s+message\\b|\\bwhatsapp\\b|\\bsaying\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(text)
            val replaceSend = request.mode == WhatsAppCommand.Mode.REPLACE_SEND
            val normalSend = request.mode == WhatsAppCommand.Mode.SEND ||
                request.mode == WhatsAppCommand.Mode.DRAFT
            val bareAlsoAdd = (request.mode == WhatsAppCommand.Mode.APPEND ||
                request.mode == WhatsAppCommand.Mode.APPEND_SEND) &&
                Regex("^\\s*also\\s+add\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
            if (!namesBuffer && !replaceSend && !normalSend && !bareAlsoAdd) return null
            if (request.contact.isBlank() && request.mode != WhatsAppCommand.Mode.APPEND &&
                request.mode != WhatsAppCommand.Mode.APPEND_SEND &&
                request.mode != WhatsAppCommand.Mode.REPLACE_SEND
            ) return null
            val args = JSONObject()
                .put("mode", when (request.mode) {
                    WhatsAppCommand.Mode.SEND -> "send"
                    WhatsAppCommand.Mode.DRAFT -> "draft"
                    WhatsAppCommand.Mode.APPEND -> "append"
                    WhatsAppCommand.Mode.APPEND_SEND -> "append_and_send"
                    WhatsAppCommand.Mode.REPLACE_SEND -> "replace_all_and_send"
                })
                .put("message", request.message)
            if (request.contact.isNotBlank()) args.put("contact", request.contact)
            return response("send_whatsapp_message", args)
        }
        if (request.contact.isBlank()) return null
        val action = when (request.action) {
            WhatsAppCommand.Action.OPEN_CHAT -> "open_chat"
            WhatsAppCommand.Action.VOICE_CALL -> "voice_call"
            WhatsAppCommand.Action.VIDEO_CALL -> "video_call"
            WhatsAppCommand.Action.MESSAGE -> "open_chat"
        }
        return response("whatsapp_action", JSONObject().put("action", action)
            .put("contact", request.contact))
    }

    /** "open camera", "record a video using the front camera". */
    private fun cameraCommand(text: String): JSONObject? {
        val request = CameraCommand.parseRequest(text) ?: return null
        val action = when (request.action) {
            CameraCommand.Action.OPEN, CameraCommand.Action.OPEN_VIDEO,
            CameraCommand.Action.OPEN_PHOTO -> "open"
            CameraCommand.Action.FLIP_FRONT, CameraCommand.Action.FLIP_BACK -> "switch"
            CameraCommand.Action.RECORD_BACK -> "record_back"
            CameraCommand.Action.RECORD_FRONT -> "record_front"
        }
        val args = JSONObject().put("action", action)
        request.mode?.let { args.put("mode", it) }
        request.lens?.let { args.put("lens", it) }
        return response("camera_control", args)
    }

    /** "open gallery / photos / albums" with Gallery → Albums → Photos. */
    private fun galleryCommand(text: String): JSONObject? {
        if (!GalleryPriority.isGalleryRequest(text)) return null
        val app = if (text.contains("google photos", ignoreCase = true)) {
            "Google Photos"
        } else {
            text.replace(
                Regex("^(?:please\\s+)?(?:open|launch|show|start|go\\s+to)\\s+(?:the\\s+|my\\s+)?",
                    RegexOption.IGNORE_CASE),
                ""
            ).trim().trim('.', '!')
        }
        return response("open_app", JSONObject().put("app_name", app))
    }

    /** "open VJ Siddhu Vlogs in YouTube" — never a playback request. */
    private fun youtubeChannel(text: String): JSONObject? {
        YouTubeChannelCommand.parseRecent(text)?.let { channel ->
            return response(
                "youtube_channel",
                JSONObject().put("channel", channel).put("recent", true)
            )
        }
        val channel = YouTubeChannelCommand.parse(text) ?: return null
        return response("youtube_channel", JSONObject().put("channel", channel))
    }

    /**
     * "open ChatGPT and search algorithms" / "ask Gemini what is an API".
     * These must use the AI app's own prompt box, never Google web search.
     */
    private fun aiAppSearch(text: String): JSONObject? {
        val request = AiAppCommand.parse(text) ?: return null
        val args = JSONObject()
            .put("app_name", request.appName)
            .put("query", request.query)
            .put("new_chat", request.newChat)
            .put("read_answer", request.readAnswer)
        if (request.foregroundAi) args.put("foreground_ai", true)
        return response("search_in_app", args)
    }

    /** Builds a recorder action, carrying an optional save name or target title. */
    private fun recorder(action: String, text: String): JSONObject {
        val args = JSONObject().put("action", action)
        val appTail = Regex(
            "\\s+(?:in|on|from|inside)\\s+(?:the\\s+)?(?:voice\\s+)?recorder\\b.*$",
            RegexOption.IGNORE_CASE
        )
        if (action == "save") {
            Regex("\\bas\\s+(.+?)\\s*$", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)
                ?.replace(appTail, "")
                ?.trim()?.trim('"', '\'', '.', ',')
                ?.takeIf { it.isNotEmpty() && it.length <= 60 }
                ?.let { args.put("file_name", it) }
        } else if (action == "delete" || action == "favorite") {
            val raw = Regex(
                "\\b(?:delete|remove|erase|trash|favorite|favourite|star|bookmark)\\s+" +
                    "(?:the\\s+)?(?:recording\\s+)?(?:called\\s+|named\\s+)?(.+?)\\s*$",
                RegexOption.IGNORE_CASE
            ).find(text)?.groupValues?.get(1).orEmpty()
                .replace(appTail, "")
                .replace(Regex("\\b(?:the\\s+)?(?:recordings?|voice\\s*notes?|voice\\s*memos?)\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim(' ', '"', '\'', '.', ',')
            if (raw.isNotEmpty() && raw.length <= 60 && raw.lowercase() !in setOf("this", "it", "the", "my", "last", "latest", "recent")) {
                args.put("target_name", raw)
            }
        }
        return response("control_voice_recorder", args)
    }

    private fun filterTab(text: String): JSONObject? {
        val m = FILTER_TAB_SWITCH.find(text) ?: return null
        val tab = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
        if (tab.isEmpty()) return null
        val label = tab.replaceFirstChar { it.uppercase() }
        return response("click_text", JSONObject().put("text", label))
    }

    /** Builds a share-local-file request for the File Manager -> WhatsApp flow. */
    private fun shareLocalFile(text: String): JSONObject? {
        if (!SHARE_LOCAL_FILE.containsMatchIn(text)) return null
        val file = Regex(
            "\\b(?:share|forward)\\s+(?:the\\s+)?(?:file\\s+)?(.+?)\\s+(?:to|with)\\b",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.trim()?.trim('"', '\'', ',', '.')
        val contact = Regex(
            "\\b(?:to|with)\\s+(.+?)\\s+(?:on|via|through)\\s+whatsapp\\b",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.trim()?.trim('"', '\'', ',', '.')
        if (file.isNullOrBlank() || contact.isNullOrBlank()) return null
        // Only treat it as a local file when the name looks like a filename.
        if (!file.contains('.') && !file.contains("file", ignoreCase = true)) return null
        return response(
            "share_local_file",
            JSONObject().put("file_name", file).put("whatsapp_contact", contact)
        )
    }

    /** Builds a create/select recorder-category request. */
    private fun recorderCategory(text: String): JSONObject {
        val create = Regex("\\b(?:create|make|add|new)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
        val appTail = Regex(
            "\\s+(?:in|on|for|inside)\\s+(?:the\\s+)?(?:voice\\s+)?recorder\\b.*$",
            RegexOption.IGNORE_CASE
        )
        val rawName = Regex(
            "\\bcategor(?:y|ies)\\s+(?:called\\s+|named\\s+)?(.+?)\\s*$",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)
            ?: Regex(
                "\\b(?:create|make|add|new|select|show|open|switch\\s+to)\\s+(?:a\\s+|the\\s+)?" +
                    "(.+?)\\s+categor(?:y|ies)\\b",
                RegexOption.IGNORE_CASE
            ).find(text)?.groupValues?.get(1)
        val name = rawName
            ?.replace(appTail, "")
            ?.trim()
            ?.trim('"', '\'', '.', ',')
        val args = JSONObject().put(
            "action",
            if (create) "create_category" else "select_category"
        )
        if (!name.isNullOrBlank()) args.put("category_name", name)
        return response("control_voice_recorder", args)
    }
    private fun clearRecentApp(text: String): JSONObject? {
        val names = RecentApps.parse(text) ?: return null
        val args = JSONObject()
        if (names.isNotEmpty()) {
            val arr = JSONArray()
            names.forEach { arr.put(it) }
            args.put("app_names", arr)
            if (names.size == 1) args.put("app_name", names.first())
        }
        return response("clear_recent_apps", args)
    }

    /** Builds a delete-alarm request from a label or "all alarms". */
    private fun deleteAlarm(text: String): JSONObject {
        val args = JSONObject()
        if (Regex("\\b(all|every)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            args.put("delete_all", true)
        }
        val named = Regex(
            "\\b(?:named|called)\\s+(.+?)\\s*$",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.trim()?.trim('"', '\'', '.', ',')
        val label = named?.takeIf { it.isNotEmpty() }
            ?: Regex(
                "\\b(?:delete|remove|erase|clear|trash|drop)\\s+(?:the\\s+)?(.+?)\\s+alarms?\\b",
                RegexOption.IGNORE_CASE
            ).find(text)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("all", "every") }
        if (!label.isNullOrBlank()) args.put("label", label)
        if (!args.has("delete_all") && label.isNullOrBlank()) args.put("delete_all", true)
        return response("delete_alarm", args)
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
        val stream = when {
            Regex("\\b(ring|ringtone|ringer)\\b").containsMatchIn(text) -> "ring"
            Regex("\\balarm\\b").containsMatchIn(text) -> "alarm"
            Regex("\\bnotification\\b").containsMatchIn(text) -> "notification"
            Regex("\\b(call|in[- ]call)\\b").containsMatchIn(text) -> "call"
            else -> "music"
        }
        return response(
            "set_volume",
            JSONObject().put("level", level).put("stream", stream)
        )
    }

    private fun playlist(text: String): JSONObject? {
        if (!PLAY_PLAYLIST.containsMatchIn(text)) return null
        var app: String? = null
        var body = text
        val appMatch = Regex(
            "\\s+(?:in|on)\\s+([a-z0-9 .]+)$",
            RegexOption.IGNORE_CASE
        ).find(body)
        if (appMatch != null) {
            val candidate = appMatch.groupValues[1].trim()
            if (MUSIC_APPS.containsMatchIn(candidate) && candidate.length <= 30) {
                app = candidate
                body = body.substring(0, appMatch.range.first).trim()
            }
        }
        val name = Regex(
            "\\bplaylist\\s+(?:called\\s+|named\\s+)?(.+?)\\s*$",
            RegexOption.IGNORE_CASE
        ).find(body)?.groupValues?.get(1)?.trim()
            ?.trim('"', '\'', '.', ',', ' ')
            ?: Regex(
                "\\b(?:play|put\\s+on)\\s+(?:my\\s+|the\\s+)?(.+?)\\s+playlist\\b",
                RegexOption.IGNORE_CASE
            ).find(body)?.groupValues?.get(1)?.trim()
                ?.trim('"', '\'', '.', ',', ' ')
            ?: Regex(
                "\\bfrom\\s+(?:my\\s+|the\\s+)?(.+?)\\s+playlist\\b",
                RegexOption.IGNORE_CASE
            ).find(body)?.groupValues?.get(1)?.trim()
                ?.trim('"', '\'', '.', ',', ' ')
        val cleaned = cleanPlaylistName(name)
        val args = JSONObject().put("playlist", true).put("query", "playlist")
        if (!cleaned.isNullOrBlank()) args.put("playlist_name", cleaned)
        if (!app.isNullOrBlank()) args.put("app", app)
        return response("play_music", args)
    }

    /**
     * "songs from my playlist" carries no real name; "songs from Road Trip
     * playlist" does. Strip filler so July asks instead of demanding a
     * playlist literally called "songs from my".
     */
    private fun cleanPlaylistName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var name = raw.trim().trim('"', '\'', ',', '.', ' ')
        name = name.replace(
            Regex("^(?:songs?|music|tracks?|audio|all|some)\\s+(?:from\\s+)?", RegexOption.IGNORE_CASE),
            ""
        )
        name = name.replace(
            Regex("\\s+(?:from\\s+)?(?:my|the|songs|music)$", RegexOption.IGNORE_CASE),
            ""
        )
        name = name.trim().trim('"', '\'', ',', '.', ' ')
        val generic = setOf(
            "my", "the", "songs", "song", "music", "all", "playlist", "playlists",
            "songs from my", "songs from the", "songs from"
        )
        return name.takeIf { it.length >= 2 && it.lowercase() !in generic }
    }

    private fun playMusic(text: String): JSONObject? {
        // Even when STT drops "youtube", a recent/latest/newest video request
        // must never route to Echo Music.
        if (RECENT_VIDEO_REQUEST.containsMatchIn(text)) return null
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
        if (RECENT_VIDEO_REQUEST.containsMatchIn(text)) return null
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

    private fun quickControl(text: String): JSONObject? {
        if (SCREENSHOT.containsMatchIn(text)) {
            return response(
                "quick_tile_control",
                JSONObject().put("tile", "screenshot").put("state", "toggle")
            )
        }
        if (QR_SCAN.containsMatchIn(text)) return response("open_qr_scanner", JSONObject())

        if (!text.contains("hotspot") && !text.contains("tether")) {
            val connect = WIFI_CONNECT.find(text)?.groupValues?.get(1)
                ?.trim()?.trim('"', '\'', '.', ',', ' ')
            if (!connect.isNullOrBlank()) {
                return response(
                    "wifi_control",
                    JSONObject().put("action", "connect").put("network_name", connect)
                )
            }
            if (WIFI_DISCONNECT.containsMatchIn(text)) {
                return response("wifi_control", JSONObject().put("action", "disconnect"))
            }
            if (WIFI_TOGGLE.containsMatchIn(text)) {
                val action = desiredAction(text) ?: "status"
                return response("wifi_control", JSONObject().put("action", action))
            }
        }

        if (HOTSPOT.containsMatchIn(text)) return hotspotCommand(text)
        if (BRIGHTNESS.containsMatchIn(text)) return brightnessCommand(text)

        if (AUDIO_MODE.containsMatchIn(text) && !text.contains("volume")) {
            val mode = when {
                Regex("\\b(silent|mute|muted)\\b").containsMatchIn(text) -> "silent"
                Regex("\\bvibrat").containsMatchIn(text) -> "vibrate"
                Regex("\\b(ring|ringer|normal|sound)\\b").containsMatchIn(text) -> "ring"
                else -> return null
            }
            return response("audio_control", JSONObject().put("mode", mode))
        }

        if (LOCATION_CMD.containsMatchIn(text)) return tileCommand("location", text)
        if (SCREEN_TIMEOUT.containsMatchIn(text)) return screenTimeoutCommand(text)
        if (DARK_MODE.containsMatchIn(text)) return tileCommand("dark_mode", text)
        if (BATTERY_SAVER.containsMatchIn(text)) return tileCommand("battery_saver", text)
        if (AIRPLANE.containsMatchIn(text)) return tileCommand("airplane_mode", text)
        if (MOBILE_DATA.containsMatchIn(text)) return tileCommand("mobile_data", text)
        if (AUTO_ROTATE.containsMatchIn(text)) return tileCommand("auto_rotate", text)
        if (NIGHT_LIGHT.containsMatchIn(text)) return tileCommand("night_light", text)
        if (NFC.containsMatchIn(text)) return tileCommand("nfc", text)
        return null
    }

    private fun hotspotCommand(text: String): JSONObject {
        val password = Regex(
            "password\\s*(?:to|is|as|:)?\\s*([A-Za-z0-9!@#$%^&*._-]{8,63})",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)
        if (password != null) {
            return response(
                "hotspot_control",
                JSONObject().put("action", "set_password").put("password", password)
            )
        }
        val limit = Regex(
            "(?:only|allow|limit|max(?:imum)?)\\D{0,14}(\\d{1,2})\\s*" +
                "(?:people|persons?|devices?|phones?|users?)?",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (limit != null && (text.contains("limit") || text.contains("only") ||
                text.contains("allow") || text.contains("max"))
        ) {
            return response(
                "hotspot_control",
                JSONObject().put("action", "set_limit").put("max_connections", limit)
            )
        }
        val action = desiredAction(text)
        return when (action) {
            "on", "off" -> response("hotspot_control", JSONObject().put("action", action))
            else -> response("hotspot_control", JSONObject().put("action", "configure"))
        }
    }

    private fun brightnessCommand(text: String): JSONObject {
        val args = JSONObject()
        val level = Regex("(\\d{1,3})\\s*%").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("brightness\\D{0,10}(\\d{1,3})\\b")
                .find(text)?.groupValues?.get(1)?.toIntOrNull()
        when {
            Regex("\\b(auto|adaptive|automatic)\\b").containsMatchIn(text) -> {
                args.put("auto", !OFF_WORD.containsMatchIn(text))
            }
            level != null && level in 0..100 -> args.put("level_percent", level)
            Regex("\\b(max|maximum|full|brightest)\\b").containsMatchIn(text) ->
                args.put("delta", "max")
            Regex("\\b(min|minimum|dimmest)\\b").containsMatchIn(text) ->
                args.put("delta", "min")
            Regex("\\b(down|decrease|lower|dim|dimmer)\\b").containsMatchIn(text) ->
                args.put("delta", "down")
            else -> args.put("delta", "up")
        }
        return response("brightness_control", args)
    }

    private fun screenTimeoutCommand(text: String): JSONObject {
        val match = Regex(
            "(\\d{1,3})\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\\b",
            RegexOption.IGNORE_CASE
        ).find(text)
        val args = JSONObject().put("tile", "screen_timeout")
        if (match != null) {
            val value = match.groupValues[1].toIntOrNull()
            val unit = match.groupValues[2].lowercase()
            if (value != null) {
                val ms = when {
                    unit.startsWith("h") -> value * 60 * 60_000
                    unit.startsWith("m") -> value * 60_000
                    else -> value * 1_000
                }
                args.put("state", "on").put("value", ms)
                return response("quick_tile_control", args)
            }
        }
        args.put("state", "open")
        return response("quick_tile_control", args)
    }

    private fun tileCommand(tile: String, text: String): JSONObject {
        val state = when (desiredAction(text)) {
            "on" -> "on"
            "off" -> "off"
            else -> "open"
        }
        return response(
            "quick_tile_control",
            JSONObject().put("tile", tile).put("state", state)
        )
    }

    /** Torch, Do Not Disturb, speakerphone and quick-settings panels. */
    private fun system(text: String): JSONObject? {        val target = when {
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

    /** Builds a calendar_action from "add/change/delete event ... on ... at ...". */
    private fun calendarCommand(text: String): JSONObject? {
        if (!CALENDAR_WORD.containsMatchIn(text)) return null
        val action = when {
            CAL_DELETE.containsMatchIn(text) && CALENDAR_WORD.containsMatchIn(text) -> "delete"
            CAL_MODIFY.containsMatchIn(text) && CALENDAR_WORD.containsMatchIn(text) -> "modify"
            CAL_CREATE.containsMatchIn(text) && CALENDAR_WORD.containsMatchIn(text) -> "add"
            else -> return null
        }
        // "open calendar" / "launch the calendar app" is app launching, not an edit.
        if (Regex("^\\s*(?:open|launch|show)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(text) && action == "add"
        ) return null

        val dateText = CAL_DATE.find(text)?.value?.trim()
        val timeText = CAL_TIME.find(text)?.value?.trim()
        var title = text
            .replace(CAL_TIME, " ")
            .replace(CAL_DATE, " ")
            .replace(CALENDAR_WORD, " ")
            .replace(
                Regex(
                    "\\b(?:add|create|schedule|put|set|make|new|an?|the|on|at|for|to|my|" +
                        "please|modify|change|move|reschedule|update|rename|edit|delete|" +
                        "remove|cancel|erase|trash|called|named|titled)\\b",
                    RegexOption.IGNORE_CASE
                ),
                " "
            )
            .replace(Regex("\\s+"), " ")
            .trim(' ', ',', '.', '!', '?', '"', '\'')
        // "rename X to Y": keep Y as the new title.
        var newTitle: String? = null
        if (action == "modify" && Regex("\\brename\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(text)
        ) {
            val whole = Regex("\\brename\\b\\s+(.+?)\\s+\\bto\\b\\s+(.+?)\\s*$",
                RegexOption.IGNORE_CASE).find(text)
            if (whole != null) {
                title = whole.groupValues[1].trim()
                newTitle = whole.groupValues[2].trim()
            }
        }
        if (title.isBlank() || title.length > 80) return null

        val args = JSONObject()
            .put("action", action)
            .put("title", title)
        if (!dateText.isNullOrBlank()) args.put("date_text", dateText)
        if (!timeText.isNullOrBlank()) {
            args.put("time_text", timeText)
            if (action == "modify") args.put("new_time", timeText)
        }
        if (!newTitle.isNullOrBlank()) args.put("new_title", newTitle)
        return response("calendar_action", args)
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

    /** Incoming-call commands: answer (optionally on speaker), decline, or silence. */
    private fun callControl(text: String): JSONObject? {
        // Silence wins over the generic "mute" volume rule, and never answers.
        if (CALL_SILENCE.containsMatchIn(text) && !CALL_ATTEND.containsMatchIn(text)) {
            return response("silence_call", JSONObject())
        }
        if (CALL_DECLINE.containsMatchIn(text)) {
            return response("decline_call", JSONObject())
        }
        if (CALL_ATTEND.containsMatchIn(text)) {
            val speaker = CALL_SPEAKER.containsMatchIn(text)
            return response("answer_call", JSONObject().put("speaker", speaker))
        }
        return null
    }

    /** Gmail summaries. Drafting needs the model, so it is not routed here. */
    private fun gmailCommand(text: String): JSONObject? {
        // "call Kumar" and "message Kumar" must never be mistaken for mail.
        if (Regex("\\b(?:call|dial|phone|ring|message|whatsapp|sms|text)\\b",
                RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) return null

        GMAIL_FROM.find(text)?.let { match ->
            val sender = match.groupValues[1]
                .replace(Regex("\\b(?:mail|mails|email|emails|gmail|inbox|please)\\b",
                    RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim(' ', '.', ',', '!', '?', '"', '\'')
            if (sender.isNotEmpty() && sender.length <= 40) {
                return response(
                    "gmail_sender_summary",
                    JSONObject().put("sender_name", sender)
                )
            }
        }
        if (GMAIL_UNREAD.containsMatchIn(text)) {
            return response("gmail_unread_summary", JSONObject())
        }
        return null
    }

    private fun call(text: String): JSONObject? {
        // "ring volume", "phone torch" and similar are device commands, not calls.
        if (Regex("\\b(volume|wi-?fi|bluetooth|torch|settings|screen|status|battery|model)\\b")
                .containsMatchIn(text)
        ) return null
        val raw = CALL.find(text)?.groupValues?.get(1)?.trim() ?: return null
        if (COMPLEX.containsMatchIn(raw)) return null
        // "call Vikram from SIM 1" / "call Vikram on SIM 2".
        val simRegex = Regex(
            "\\b(?:from|on|using)\\s+(?:sim\\s*)?([12])\\b",
            RegexOption.IGNORE_CASE
        )
        val sim = simRegex.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val name = raw
            .replace(simRegex, " ")
            .replace(Regex("^(?:the|my)\\s+"), "")
            .replace(Regex("\\s+on\\s+(?:the\\s+)?speaker(?:phone)?$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (name.isEmpty() || name.length > 60) return null
        val args = JSONObject().put("name_or_number", name)
        if (sim != null) args.put("sim", sim)
        return response("call_contact", args)
    }

    private fun alarm(text: String): JSONObject? {
        val (hour, minute) = parseTime(text) ?: return null
        val note = AlarmNotes.parse(text)
        val args = JSONObject()
            .put("hour", hour)
            .put("minute", minute)
        // Only attach a label when the user actually gave a purpose. A bare
        // "alarm at 5 am" must not get a bogus "July alarm" note.
        if (note.isNotBlank()) args.put("label", note)
        return response("set_alarm", args)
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

    /** "delete all timers" vs "delete the 5 minute timer". */
    private fun timerDelete(text: String): JSONObject? {
        val spec = TimerDeleteRequest.parse(text) ?: return null
        val args = JSONObject()
        if (spec.deleteAll) args.put("delete_all", true)
        else spec.seconds?.let { args.put("seconds", it) }
        return response("delete_timer", args)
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
