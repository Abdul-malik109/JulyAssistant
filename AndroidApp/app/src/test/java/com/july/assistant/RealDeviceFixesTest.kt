package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the ten real-device fixes. */
class RealDeviceFixesTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    @Test
    fun recentAppsParsesTwoNames() {
        assertEquals(
            listOf("Settings", "Drive"),
            RecentApps.parse("clear Settings and Drive from recent apps")
        )
    }

    @Test
    fun recentAppsParsesCommaListAndClearAll() {
        assertEquals(
            listOf("YouTube", "Chrome", "Maps"),
            RecentApps.parse("close YouTube, Chrome and Maps in recents")
        )
        assertTrue(RecentApps.parse("clear all recent apps")!!.isEmpty())
        assertEquals(null, RecentApps.parse("open Instagram"))
    }

    @Test
    fun routesMultipleRecentAppsWithAppNames() {
        val c = call("clear Settings and Drive from recent apps")!!
        assertEquals("clear_recent_apps", c.getString("name"))
        val names = c.getJSONObject("arguments").getJSONArray("app_names")
        assertEquals(2, names.length())
        assertEquals("settings", names.getString(0))
        assertEquals("drive", names.getString(1))
    }

    @Test
    fun routesDeleteAllAlarms() {
        val c = call("delete all alarms")!!
        assertEquals("delete_alarm", c.getString("name"))
        assertTrue(c.getJSONObject("arguments").getBoolean("delete_all"))
    }

    @Test
    fun routesNamedAlarmDeletion() {
        val a = call("delete the alarm named July alarm")!!.getJSONObject("arguments")
        assertEquals("july alarm", a.getString("label"))
        assertFalse(a.optBoolean("delete_all", false))
    }

    @Test
    fun routesTimerDismissal() {
        assertEquals("dismiss_timer", call("dismiss the timer")!!.getString("name"))
    }

    @Test
    fun spokenTileLabelsAreNaturalEnglish() {
        assertEquals("battery saver", SpokenLabels.tile("battery_saver"))
        assertEquals("dark mode", SpokenLabels.tile("dark_mode"))
        assertEquals("auto-rotate", SpokenLabels.tile("auto_rotate"))
        assertEquals("mobile data", SpokenLabels.tile("mobile_data"))
        assertEquals("airplane mode", SpokenLabels.tile("airplane_mode"))
        // Nothing should ever be spoken with an underscore.
        listOf(
            "battery_saver", "dark_mode", "auto_rotate", "mobile_data",
            "airplane_mode", "night_light", "screen_timeout"
        ).forEach { assertFalse(SpokenLabels.tile(it).contains('_')) }
    }

    @Test
    fun registryExposesNewArgumentsAndTool() {
        assertNotNull(ToolRegistry.get("delete_alarm"))
        val recents = ToolRegistry.get("clear_recent_apps")!!
        val props = recents.parameters.getJSONObject("properties")
        assertTrue(props.has("app_names"))
        assertTrue(props.has("app_name"))
    }

    @Test
    fun driveAccountsNormalizesHyphensAndEmail() {
        assertTrue(
            DriveAccounts.matches("d-r-e-w-m-a-x-i-n-e-7-2", "drewmaxine72@gmail.com")
        )
        assertTrue(DriveAccounts.matches("drewmaxine72@gmail.com", "Maxine Drew"))
        assertTrue(DriveAccounts.matches("Maxine Drew", "drew.maxine72@gmail.com"))
        assertFalse(DriveAccounts.matches("drewmaxine72", "someoneelse@gmail.com"))
        assertEquals("drewmaxine72", DriveAccounts.normalize("d-r-e-w-m-a-x-i-n-e-7-2"))
        assertEquals("drewmaxine72", DriveAccounts.normalize("Drew Maxine72@gmail.com"))
    }

    @Test
    fun brightnessCurveIsMonotonicAndPerceptual() {
        assertEquals(BrightnessCurve.toSystem(1), BrightnessCurve.toSystem(0))
        assertEquals(255, BrightnessCurve.toSystem(100))
        // A 32 % request must not fall to 29 % of the 1..255 scale.
        val v32 = BrightnessCurve.toSystem(32)
        assertTrue(v32 in 90..105)
        assertTrue(BrightnessCurve.toSystem(50) > BrightnessCurve.toSystem(40))
        assertTrue(BrightnessCurve.toSystem(80) > BrightnessCurve.toSystem(70))
        for (p in 1..100) assertTrue(BrightnessCurve.toSystem(p) in 1..255)
    }

    @Test
    fun routesLocalFileShareToWhatsApp() {
        val c = call("share resume.pdf to Krishna on WhatsApp")!!
        assertEquals("share_local_file", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("resume.pdf", a.getString("file_name"))
        assertEquals("krishna", a.getString("whatsapp_contact"))
    }

    @Test
    fun registryExposesShareLocalFile() {
        assertNotNull(ToolRegistry.get("share_local_file"))
    }

    @Test
    fun brightnessPercentRoundTripsPerceptualCurve() {
        for (pct in listOf(10, 30, 32, 35, 50, 75, 100)) {
            val sys = BrightnessCurve.toSystem(pct)
            assertEquals(pct, BrightnessCurve.toPercent(sys))
        }
    }

    @Test
    fun recorderCategoryStripsAppSuffix() {
        val c = call("Create category Work in voice recorder")!!
        assertEquals("control_voice_recorder", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("create_category", a.getString("action"))
        assertEquals("work", a.getString("category_name"))
    }

    @Test
    fun recorderDeleteExtractsNamedRecording() {
        val c = call("delete meeting recording in voice recorder")!!
        assertEquals("control_voice_recorder", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("delete", a.getString("action"))
        assertEquals("meeting", a.getString("target_name"))
    }

    @Test
    fun filterTabSwitchRoutesToClickText() {
        val c = call("switch to images")!!
        assertEquals("click_text", c.getString("name"))
        assertEquals("Images", c.getJSONObject("arguments").getString("text"))
    }

    @Test
    fun driveAccountsFuzzyMatchesSpeechVariants() {
        assertTrue(DriveAccounts.matches("drew maxin 72", "drewmaxine72@gmail.com"))
        assertTrue(DriveAccounts.matches("true maxine 72", "drewmaxine72@gmail.com"))
        assertFalse(DriveAccounts.matches("drewmaxine99", "drewmaxine72@gmail.com"))
    }

    @Test
    fun emailSwitchSubsetIncludesAccountTool() {
        val names = ToolRegistry.subsetFor("switch to drewmaxine72@gmail.com").map { it.name }
        assertTrue("switch_google_account missing", "switch_google_account" in names)
    }

    // ------------------------------------------------------------- YouTube

    @Test
    fun youtubeGodModeMatchesPipeSeparatedTitle() {
        val spec = MusicRouting.parseYouTubeQuery("god mode")
        assertTrue(
            MusicRouting.youtubeTitleMatches(
                spec,
                "God Mode | Suriya | RJ Balaji | Karuppu | Sai Abhyankkar"
            )
        )
        assertTrue(
            MusicRouting.youtubeTitleMatches(
                spec,
                "God Mode - Official Video | Suriya | Sai Abhyankkar"
            )
        )
    }

    @Test
    fun youtubeRecentVideoUsesSearchWithoutRecencyWords() {
        val spec = MusicRouting.parseYouTubeQuery("vj siddhu vlogs recent video")
        assertTrue(spec.wantsRecent)
        assertEquals("vj siddhu vlogs", spec.searchQuery)
        // Recency is handled by choosing the first video card, not the title.
        assertFalse(MusicRouting.youtubeTitleMatches(spec, "Random unrelated upload"))
        assertEquals(
            "vj siddhu vlogs",
            MusicRouting.parseYouTubeQuery("latest video of vj siddhu vlogs").searchQuery
        )
    }

    @Test
    fun youtubeVlogNumberMatchesHashAndRejectsNeighbours() {
        val spec = MusicRouting.parseYouTubeQuery("vj siddhu vlogs vlog no 589")
        assertEquals("589", spec.numberToken)
        assertTrue(
            MusicRouting.youtubeTitleMatches(spec, "VJ Siddhu Vlogs #589 | Funny Trip")
        )
        assertFalse(
            MusicRouting.youtubeTitleMatches(spec, "VJ Siddhu Vlogs #588 | Funny Trip")
        )
        assertFalse(
            MusicRouting.youtubeTitleMatches(spec, "VJ Siddhu Vlogs #1589 | Funny Trip")
        )
    }

    @Test
    fun youtubeEpisodeAliasesExtractTheSameNumber() {
        assertEquals("42", MusicRouting.parseYouTubeQuery("ep 42").numberToken)
        assertEquals("42", MusicRouting.parseYouTubeQuery("episode 42").numberToken)
        assertEquals("42", MusicRouting.parseYouTubeQuery("vlog #42").numberToken)
    }

    // ------------------------------------------------- campaign Gmail fixes

    @Test
    fun switchAccountRoutesToGmailWhenGmailIsActiveOrMentioned() {
        // Gmail in the foreground.
        assertEquals(
            GoogleAccountTarget.GMAIL,
            GoogleAccountTarget.infer(
                explicit = "",
                commandText = "switch to maxine drew",
                foregroundPackage = "com.google.android.gm"
            )
        )
        // Gmail named in the same sentence (the old Drive default broke this).
        assertEquals(
            GoogleAccountTarget.GMAIL,
            GoogleAccountTarget.infer(
                explicit = null,
                commandText = "go to gmail and switch to maxine drew",
                foregroundPackage = "com.android.launcher"
            )
        )
        // Gmail named in an earlier step of the same multi-step command.
        assertEquals(
            GoogleAccountTarget.GMAIL,
            GoogleAccountTarget.infer(
                explicit = null,
                commandText = "switch to maxine drew",
                foregroundPackage = "com.android.launcher",
                previousSteps = listOf("go to gmail")
            )
        )
        // A Drive sentence keeps the existing Drive behaviour.
        assertEquals(
            GoogleAccountTarget.DRIVE,
            GoogleAccountTarget.infer(
                explicit = null,
                commandText = "switch google drive account to maxine drew",
                foregroundPackage = "com.google.android.apps.docs"
            )
        )
        // Explicit tool arguments always win.
        assertEquals(
            GoogleAccountTarget.GMAIL,
            GoogleAccountTarget.infer("gmail", null, "com.google.android.apps.docs")
        )
    }

    @Test
    fun switchAccountSchemaExposesTargetApp() {
        val props = ToolRegistry.get("switch_google_account")!!
            .parameters.getJSONObject("properties")
        assertTrue(props.has("target_app"))
        assertTrue(props.has("account_hint"))
    }

    @Test
    fun oneLineSummaryIsCappedAndNumbered() {
        val raw = "1. Kumar asks whether you are free to meet tomorrow at 5 PM.\n" +
            "2. LinkedIn says three recruiters viewed your profile and saved your CV."
        val lines = EmailComposer.parseSummaryLines(raw, 2)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("Kumar"))
        assertTrue(lines[1].contains("LinkedIn"))
        assertFalse(lines[0].startsWith("1."))
        assertTrue(lines.all { it.split(' ').size <= 18 })

        val long = EmailComposer.capWords(
            "one two three four five six seven eight nine ten eleven twelve thirteen " +
                "fourteen fifteen sixteen seventeen eighteen nineteen twenty"
        )
        assertEquals(18, long.trimEnd('.').split(' ').size)
        assertTrue(long.endsWith("."))
    }

    @Test
    fun offlineSummaryFallsBackToSenderAndSubject() {
        val line = EmailComposer.fallbackEmailLine("Kumar <kumar@example.com>", "Can we go out?")
        assertTrue(line.startsWith("Kumar:"))
        assertTrue(line.contains("Can we go out"))
    }

    @Test
    fun toRecipientNormalisesSpokenAndPlainAddresses() {
        assertEquals(
            "am4027@srmist.edu.in",
            EmailHelper.normalizeAccountHint("am4027 at srmist dot edu dot in")
        )
        assertEquals(
            "hiridikadersh@gmail.co.in",
            EmailHelper.normalizeAccountHint("h-i-r-i-d-i-k-a-d-e-r-s-h at gmail dot co dot in")
        )
        // A plain sender name is never rewritten.
        assertEquals("Maxine Drew", EmailHelper.normalizeAccountHint("Maxine Drew"))
        assertEquals(
            "drewmaxine72@gmail.com",
            EmailHelper.normalizeSpokenEmail("drewmaxine72@gmail.com")
        )
    }

    // ---------------------------------------------------------- batch 1 fixes

    @Test
    fun packageResolverLaunchesUniqueMatch() {
        val apps = listOf(
            PackageResolver.Launchable("Camera", "com.vendor.camera"),
            PackageResolver.Launchable("Notes", "com.vendor.notes")
        )
        val result = PackageResolver.resolve("open the camera app", apps)
        assertTrue(result is PackageResolver.Result.Single)
        assertEquals(
            "com.vendor.camera",
            (result as PackageResolver.Result.Single).app.packageName
        )
    }

    @Test
    fun packageResolverReportsSameLabelConflict() {
        val apps = listOf(
            PackageResolver.Launchable("Gallery", "com.vendor.gallery"),
            PackageResolver.Launchable("Gallery", "com.other.gallery"),
            PackageResolver.Launchable("Gmail", "com.google.android.gm")
        )
        val result = PackageResolver.resolve("open gallery", apps)
        assertTrue(result is PackageResolver.Result.Conflict)
        assertEquals(2, (result as PackageResolver.Result.Conflict).apps.size)
    }

    @Test
    fun packageResolverRejectsUnknownApp() {
        val apps = listOf(PackageResolver.Launchable("Camera", "com.vendor.camera"))
        assertTrue(PackageResolver.resolve("banking", apps) is PackageResolver.Result.None)
    }

    @Test
    fun calendarDatesResolveRelativeAndAbsoluteDays() {
        val now = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.JANUARY, 5, 10, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val tomorrow = CalendarDates.resolve("tomorrow", now)
        assertEquals(6, tomorrow.get(java.util.Calendar.DAY_OF_MONTH))
        assertEquals(0, tomorrow.get(java.util.Calendar.HOUR_OF_DAY))

        val after = CalendarDates.resolve("day after tomorrow", now)
        assertEquals(7, after.get(java.util.Calendar.DAY_OF_MONTH))

        val december = CalendarDates.resolve("December 20", now)
        assertEquals(java.util.Calendar.DECEMBER, december.get(java.util.Calendar.MONTH))
        assertEquals(20, december.get(java.util.Calendar.DAY_OF_MONTH))
        assertEquals(2026, december.get(java.util.Calendar.YEAR))
    }

    @Test
    fun alarmNotesUsePurposeAndStayEmptyForPlainTime() {
        assertEquals(
            "Morning Jog",
            AlarmNotes.parse("set an alarm for 6 am for my morning jogging")
        )
        assertEquals("", AlarmNotes.parse("set an alarm at 5 am tomorrow"))
        assertEquals("", AlarmNotes.parse("set an alarm for 7 pm"))
        assertEquals("Meeting", AlarmNotes.parse("wake me up at 9 am for a meeting"))
    }

    @Test
    fun timerDeletionDistinguishesAllDurationAndDismiss() {
        assertTrue(TimerDeleteRequest.parse("delete all timers")!!.deleteAll)
        assertEquals(300, TimerDeleteRequest.parse("delete the 5 minute timer")!!.seconds)
        assertEquals(3600, TimerDeleteRequest.parse("delete the 1 hour timer")!!.seconds)
        // Plain dismiss keeps the old dismiss_timer flow.
        assertEquals(null, TimerDeleteRequest.parse("dismiss the timer"))
        assertEquals(null, TimerDeleteRequest.parse("cancel the timer"))
        assertEquals(null, TimerDeleteRequest.parse("stop the timer"))
    }

    @Test
    fun localCommandsRouteNewBatchOneTools() {
        assertEquals("delete_timer", call("delete all timers")!!.getString("name"))
        assertEquals("calendar_action", call("add an event lunch with Ravi tomorrow at 1 pm")!!
            .getString("name"))
        assertEquals(
            "choose_source",
            call("start a recording")!!.getJSONObject("arguments").getString("action")
        )
        val hotspot = call("open hotspot settings")!!
        assertEquals("hotspot_control", hotspot.getString("name"))
        assertEquals("configure", hotspot.getJSONObject("arguments").getString("action"))
    }

    @Test
    fun registryExposesCalendarAndTimerDeletion() {
        assertNotNull(ToolRegistry.get("calendar_action"))
        assertNotNull(ToolRegistry.get("delete_timer"))
    }

    // ---------------------------------------------------- Gmail improvements

    @Test
    fun gmailAlreadyActiveAccountMatchesTopHeader() {
        val header = listOf("Maxine Drew", "drewmaxine72@gmail.com")
        assertTrue(GmailAccountMatch.matches("drewmaxine72@gmail.com", header))
        assertTrue(GmailAccountMatch.matches("Maxine Drew", header))
        assertTrue(GmailAccountMatch.matches("maxine at the rate gmail dot com", header))
        assertFalse(GmailAccountMatch.matches("someoneelse99@gmail.com", header))
        assertFalse(GmailAccountMatch.matches("Kumar", header))
    }

    @Test
    fun gmailCompoundSenderMatchesCachedEmail() {
        GmailSessionCache.clear()
        GmailSessionCache.save(
            listOf(
                GmailSessionCache.Item(0, "Jia (Unstop)", "Your application", "Shortlisted"),
                GmailSessionCache.Item(0, "Kumar", "Lunch tomorrow", "Are you free?")
            ),
            0
        )
        val hits = GmailSessionCache.resolveAll("Jia from Unstop")
        assertEquals(1, hits.size)
        assertEquals("Jia (Unstop)", hits[0].sender)
        assertEquals("Jia Unstop", GmailSessionCache.searchQuery("Jia from Unstop"))
        // The router must keep the whole compound phrase, not just "Unstop".
        val routed = call("what is from Jia from Unstop")!!
        assertEquals("gmail_sender_summary", routed.getString("name"))
        assertEquals(
            "jia from unstop",
            routed.getJSONObject("arguments").getString("sender_name")
        )
        GmailSessionCache.clear()
    }

    @Test
    fun gmailCacheSurvivesThirtySecondsButExpiresAfterTenMinutes() {
        GmailSessionCache.clear()
        val start = 1_000_000L
        GmailSessionCache.save(
            listOf(GmailSessionCache.Item(0, "Kumar", "Hello", "Body")),
            0,
            now = start
        )
        assertEquals(1, GmailSessionCache.all(now = start + 30_000L).size)
        assertTrue(GmailSessionCache.all(now = start + 9 * 60_000L).isNotEmpty())
        assertTrue(GmailSessionCache.all(now = start + GmailSessionCache.TTL_MS + 1L).isEmpty())
        GmailSessionCache.clear()
    }

    @Test
    fun gmailComposeDraftBuildsMailtoWithoutSenderQuestion() {
        // The compose schema no longer asks for a sender account.
        val tool = ToolRegistry.get("gmail_compose_draft")!!
        val props = tool.parameters.getJSONObject("properties")
        assertTrue(props.has("recipient"))
        assertFalse(props.has("account_hint"))

        assertTrue(GmailDraftComposer.needsContent("", ""))
        assertFalse(GmailDraftComposer.needsContent("", "say I will be late tomorrow"))

        val draft = GmailDraftComposer.compose(
            recipient = "maxine@example.com",
            subject = "",
            message = "say I will be late tomorrow",
            modelSubject = null,
            modelBody = null
        )
        assertEquals("maxine@example.com", draft.recipient)
        assertTrue(draft.subject.isNotBlank())
        assertTrue(draft.body.contains("late"))
        val mailto = GmailDraftComposer.mailto(draft)
        assertTrue(mailto.startsWith("mailto:maxine%40example.com?subject="))
        assertTrue(mailto.contains("&body="))
        assertFalse(mailto.contains("account_hint"))
    }

    // ---------------------------------------------------------------- Batch 3

    @Test
    fun myPeopleParsesSlashAliasesAndOptionalEmail() {
        val text = "Krishna | kissah / krishna | krishna@example.com\n" +
            "Sudharson | sudhar-son, son\n" +
            "# a comment line\n" +
            "Hiridik Adersh | hiridik adersh / dik | hiridikadersh@gmail.com"
        val entries = MyPeople.parse(text)
        assertEquals(3, entries.size)

        assertEquals("Krishna", entries[0].contactName)
        assertEquals(listOf("kissah", "krishna"), entries[0].aliases)
        assertEquals("krishna@example.com", entries[0].email)

        assertEquals("Sudharson", entries[1].contactName)
        assertEquals(listOf("sudhar-son", "son"), entries[1].aliases)
        assertTrue(entries[1].email == null)

        assertEquals("Hiridik Adersh", entries[2].contactName)
        assertEquals("hiridikadersh@gmail.com", entries[2].email)
    }

    @Test
    fun myPeopleRankAndResolveNicknamesBeforeContacts() {
        val entries = MyPeople.parse(
            "Krishna | kissah / krishna | krishna@example.com\n" +
                "Hiridik Adersh | hiridik adersh / dik | hiridikadersh@gmail.com\n" +
                "Sudharson | sudhar-son / son"
        )
        // Exact spoken nickname resolves to the saved contact name.
        assertEquals("Krishna", MyPeople.resolve(entries, "kissah")?.contactName)
        assertEquals("Hiridik Adersh", MyPeople.resolve(entries, "Dik")?.contactName)
        // Hyphen-insensitive normalisation still matches the alias.
        assertEquals("Sudharson", MyPeople.resolve(entries, "sudharson")?.contactName)
        // The optional email travels with the resolved entry for Gmail.
        assertEquals(
            "hiridikadersh@gmail.com",
            MyPeople.resolve(entries, "dik")?.email
        )
    }

    @Test
    fun myPeopleEncodeRoundTripsThroughParse() {
        val entries = listOf(
            MyPeople.Entry("Krishna", listOf("kissah", "krishna"), "krishna@example.com"),
            MyPeople.Entry("Sudharson", listOf("son"))
        )
        val encoded = MyPeople.encode(entries)
        assertEquals(entries, MyPeople.parse(encoded))
    }

    @Test
    fun ordinalChoiceUnderstandsSpokenPositions() {
        assertEquals(0, OrdinalChoice.index("the first one"))
        assertEquals(0, OrdinalChoice.index("1st"))
        assertEquals(0, OrdinalChoice.index("1st one"))
        assertEquals(0, OrdinalChoice.index("number 1"))
        assertEquals(1, OrdinalChoice.index("second"))
        assertEquals(1, OrdinalChoice.index("2nd one"))
        assertEquals(2, OrdinalChoice.index("number three"))
        assertEquals(3, OrdinalChoice.index("the fourth"))
        assertEquals(-1, OrdinalChoice.index("Krishna"))
        assertEquals(-1, OrdinalChoice.index(""))
    }

    @Test
    fun whatsAppParsesVideoAndVoiceCallPhrasings() {
        val video = WhatsAppCommand.parse("video call Krishna on WhatsApp")
        assertEquals(WhatsAppCommand.Action.VIDEO_CALL, video?.action)
        assertEquals("Krishna", video?.contact)

        val makeVideo = WhatsAppCommand.parse("make a video call to Krishna on whatsapp")
        assertEquals(WhatsAppCommand.Action.VIDEO_CALL, makeVideo?.action)
        assertEquals("Krishna", makeVideo?.contact)

        val whatsappVideo = WhatsAppCommand.parse("whatsapp video call Krishna")
        assertEquals(WhatsAppCommand.Action.VIDEO_CALL, whatsappVideo?.action)
        assertEquals("Krishna", whatsappVideo?.contact)

        val voice = WhatsAppCommand.parse("make a call to Krishna on WhatsApp")
        assertEquals(WhatsAppCommand.Action.VOICE_CALL, voice?.action)
        assertEquals("Krishna", voice?.contact)

        val voiceCall = WhatsAppCommand.parse("voice call Krishna on whatsapp")
        assertEquals(WhatsAppCommand.Action.VOICE_CALL, voiceCall?.action)
        assertEquals("Krishna", voiceCall?.contact)

        val asVideo = WhatsAppCommand.parse("call Krishna on WhatsApp as a video call")
        assertEquals(WhatsAppCommand.Action.VIDEO_CALL, asVideo?.action)
    }

    @Test
    fun cameraCommandsSwitchModeAndLensWithoutRecording() {
        val video = CameraCommand.parseRequest("open camera in video mode")
        assertEquals(CameraCommand.Action.OPEN_VIDEO, video?.action)
        assertEquals("video", video?.mode)

        val photo = CameraCommand.parseRequest("switch camera to photo mode")
        assertEquals(CameraCommand.Action.OPEN_PHOTO, photo?.action)
        assertEquals("photo", photo?.mode)

        val front = CameraCommand.parseRequest("flip to front camera")
        assertEquals(CameraCommand.Action.FLIP_FRONT, front?.action)
        assertEquals("front", front?.lens)
        // Flipping never starts a recording.
        assertFalse(front?.action == CameraCommand.Action.RECORD_FRONT)

        val back = CameraCommand.parseRequest("use the back camera")
        assertEquals(CameraCommand.Action.FLIP_BACK, back?.action)
        assertEquals("back", back?.lens)

        // An explicit record still records, and a selfie means the front lens.
        val record = CameraCommand.parseRequest("record a selfie video")
        assertEquals(CameraCommand.Action.RECORD_FRONT, record?.action)
    }

    @Test
    fun aiOpenAndAskStaysOneInAppRequest() {
        // The splitter must not break "open X and search Y" into two commands.
        assertEquals(1, CommandSplitter.split("open ChatGPT and search algorithms").size)

        val request = AiAppCommand.parse("open ChatGPT and search algorithms")
        assertEquals("ChatGPT", request?.appName)
        assertEquals("algorithms", request?.query)

        val ask = AiAppCommand.parse("ask Gemini what is an API")
        assertEquals("Gemini", ask?.appName)
        assertEquals("what is an API", ask?.query)

        val inApp = AiAppCommand.parse("search recursion in Claude")
        assertEquals("Claude", inApp?.appName)
        assertEquals("recursion", inApp?.query)

        // Routing must produce search_in_app, never a plain web search.
        val routed = call("open ChatGPT and search algorithms")!!
        assertEquals("search_in_app", routed.getString("name"))
        val args = routed.getJSONObject("arguments")
        assertEquals("ChatGPT", args.getString("app_name"))
        assertEquals("algorithms", args.getString("query"))
    }

    @Test
    fun aiQueryCleanupAndExplicitReadAloudGating() {
        val cleaned = AiAppCommand.parse("search for what is meant by ai in ChatGPT")
        assertEquals("ChatGPT", cleaned?.appName)
        assertEquals("what is meant by ai", cleaned?.query)
        assertFalse(cleaned?.readAnswer == true)

        val asked = AiAppCommand.parse("ask Gemini for what is the review about doomsday")
        assertEquals("what is the review about doomsday", asked?.query)
        assertFalse(asked?.readAnswer == true)

        val readIt = AiAppCommand.parse("ask ChatGPT what is an API and read it")
        assertEquals("ChatGPT", readIt?.appName)
        assertTrue(readIt?.readAnswer == true)

        val readThis = AiAppCommand.parse("open Gemini and search recursion and read this")
        assertEquals("recursion and read this", readThis?.query)
        assertTrue(readThis?.readAnswer == true)

        val readAnswer = AiAppCommand.parse("ask Claude to explain recursion and read the answer")
        assertTrue(readAnswer?.readAnswer == true)

        val tellMe = AiAppCommand.parse("ask Gemini what is an API and tell me what it says")
        assertTrue(tellMe?.readAnswer == true)

        val routed = call("ask ChatGPT what is an API and read it")!!
        assertEquals("search_in_app", routed.getString("name"))
        assertEquals(true, routed.getJSONObject("arguments").getBoolean("read_answer"))
    }

    @Test
    fun whatsappRecentChipRequiresStrictExactName() {
        val recent = WaTestNode(
            id = "com.whatsapp:id/recent_container",
            children = listOf(
                WaTestNode(
                    id = "com.whatsapp:id/recent_contact_name",
                    text = "Kissah Vlogs"
                )
            )
        )
        assertTrue(
            WhatsAppRowSelector.findRecentContactRows(
                listOf(recent),
                idSuffix = { it.id },
                textOf = { it.text },
                descriptionOf = { it.desc },
                childrenOf = { it.children },
                contactName = "Kissah"
            ).isEmpty()
        )
        assertEquals(
            1,
            WhatsAppRowSelector.findRecentContactRows(
                listOf(recent),
                idSuffix = { it.id },
                textOf = { it.text },
                descriptionOf = { it.desc },
                childrenOf = { it.children },
                contactName = "kissah vlogs"
            ).size
        )
    }

    @Test
    fun mapsDetectsLocationOffAndStartPoint() {
        assertTrue(
            MapsAssistant.isLocationOff(
                listOf("Turn on location", "To continue, turn on device location")
            )
        )
        assertTrue(MapsAssistant.isLocationOff(listOf("Location accuracy", "OK", "No thanks")))
        assertFalse(MapsAssistant.isLocationOff(listOf("Directions", "Search here")))

        assertTrue(MapsAssistant.needsStartPoint(listOf("Choose start location")))
        assertTrue(MapsAssistant.needsStartPoint(listOf("Your location")))
        assertFalse(MapsAssistant.needsStartPoint(listOf("Home", "Videos")))

        assertEquals("Koramangala", MapsAssistant.cleanStartPoint("from Koramangala"))
        assertEquals("office", MapsAssistant.cleanStartPoint("from my office"))
        assertEquals("airport", MapsAssistant.cleanStartPoint("I am at the airport"))
    }

    // ------------------------------------------------------------------ Batch 4

    @Test
    fun pillSingleTapTogglesLiveAndPaused() {
        val machine = PillGestureMachine(PillState.LIVE)

        machine.onDown(0)
        assertEquals(PillGestureResult.SingleTapPending, machine.onUp(100))
        // Still inside the 280 ms double-tap window.
        assertEquals(PillGestureResult.None, machine.onTapTimeout(300))
        assertEquals(
            PillGestureResult.StateChanged(PillState.PAUSED),
            machine.onTapTimeout(380)
        )
        assertEquals(PillState.PAUSED, machine.state)

        machine.onDown(1000)
        assertEquals(PillGestureResult.SingleTapPending, machine.onUp(1050))
        assertEquals(
            PillGestureResult.StateChanged(PillState.LIVE),
            machine.onTapTimeout(1330)
        )
        assertEquals(PillState.LIVE, machine.state)

        // Single tap from SLEEP returns to LIVE too.
        assertEquals(PillState.LIVE, PillGesture.stateAfterSingleTap(PillState.SLEEP))
    }

    @Test
    fun pillHoldIsPushToTalkAndDoubleTapSleeps() {
        val hold = PillGestureMachine(PillState.PAUSED)
        hold.onDown(0)
        assertEquals(PillGestureResult.PushToTalkDown, hold.onHold(220))
        assertTrue(hold.pttActive)
        assertEquals(PillState.LIVE, hold.state)
        assertEquals(PillGestureResult.PushToTalkUp, hold.onUp(320))
        assertFalse(hold.pttActive)

        // A press shorter than 220 ms is never a hold.
        val shortPress = PillGestureMachine(PillState.LIVE)
        shortPress.onDown(0)
        assertEquals(PillGestureResult.None, shortPress.onHold(180))

        val doubleTap = PillGestureMachine(PillState.LIVE)
        doubleTap.onDown(0)
        assertEquals(PillGestureResult.SingleTapPending, doubleTap.onUp(100))
        doubleTap.onDown(200)
        assertEquals(
            PillGestureResult.StateChanged(PillState.SLEEP),
            doubleTap.onUp(250)
        )
        assertEquals(PillState.SLEEP, doubleTap.state)

        // A second tap after 280 ms is a new single tap, not a double tap.
        val spaced = PillGestureMachine(PillState.LIVE)
        spaced.onDown(0)
        assertEquals(PillGestureResult.SingleTapPending, spaced.onUp(100))
        spaced.onDown(400)
        assertEquals(PillGestureResult.SingleTapPending, spaced.onUp(450))
    }

    @Test
    fun autoPauseIsSilentAndNeverAutoResumes() {
        for (trigger in AutoPauseTrigger.values()) {
            assertFalse(AutoPausePolicy.shouldSpeakConfirmation(trigger))
            assertFalse(AutoPausePolicy.shouldAutoResumeOnEnd(trigger))
            assertEquals(PillState.PAUSED, AutoPausePolicy.stateFor(trigger))

            val controller = AutoPauseController()
            assertEquals(PillState.LIVE, controller.state)
            assertEquals(PillState.PAUSED, controller.onTrigger(trigger))
            assertEquals(trigger, controller.activeTrigger)
            // The call/recording ending leaves July PAUSED (no timer resume).
            assertEquals(PillState.PAUSED, controller.onTriggerEnded(trigger))
            assertEquals(null, controller.activeTrigger)
            // Only a manual pill tap returns to LIVE.
            assertEquals(PillState.LIVE, controller.onManualPillTap())
        }
    }

    @Test
    fun whatsAppExactRowKrishnaWinsOverKrishnaKumar() {
        val titles = listOf("Krishna Kumar", "Krishna", "Krishna Stores")
        assertEquals(
            WhatsAppRowSelector.Selection.Exact(1),
            WhatsAppRowSelector.select(titles, "Krishna")
        )
        // Case-insensitive exact match.
        assertEquals(
            WhatsAppRowSelector.Selection.Exact(1),
            WhatsAppRowSelector.select(titles, "krishna")
        )
        // Only "Krishna Kumar" present: no exact match, partial fallback is last resort.
        assertEquals(
            WhatsAppRowSelector.Selection.NoExact,
            WhatsAppRowSelector.select(listOf("Krishna Kumar"), "Krishna")
        )
        assertEquals(
            0,
            WhatsAppRowSelector.bestPartialIndex(listOf("Krishna Kumar"), "Krishna")
        )
        // Two identical exact names require disambiguation.
        assertEquals(
            WhatsAppRowSelector.Selection.Ambiguous(listOf(0, 1)),
            WhatsAppRowSelector.select(listOf("Krishna", "Krishna"), "Krishna")
        )
    }

    @Test
    fun youtubeChannelArrivalNeedsNoVideosTab() {
        // Subscribe button + handle on the main channel page is enough.
        assertTrue(
            YouTubeChannelPage.isChannelPage(
                listOf("VJ Siddhu Vlogs", "@vjsiddhuvlogs", "Subscribe"),
                searchFieldPresent = false
            )
        )
        // Subscribed state with tabs but no Videos tab.
        assertTrue(
            YouTubeChannelPage.isChannelPage(
                listOf("Channel", "Home", "Shorts", "Playlists", "Subscribed"),
                searchFieldPresent = false
            )
        )
        // Handle or subscriber count alone confirms arrival.
        assertTrue(
            YouTubeChannelPage.isChannelPage(
                listOf("@somechannel", "1.2M subscribers"),
                searchFieldPresent = false
            )
        )
        // A visible search field means we are still on search results.
        assertFalse(
            YouTubeChannelPage.isChannelPage(
                listOf("VJ Siddhu Vlogs", "Subscribe"),
                searchFieldPresent = true
            )
        )
        assertFalse(YouTubeChannelPage.isChannelPage(emptyList(), searchFieldPresent = false))
        assertFalse(
            YouTubeChannelPage.isChannelPage(
                listOf("Some random result"),
                searchFieldPresent = false
            )
        )
    }

    // ------------------------------------------------------------------ Batch 5

    @Test
    fun cameraUtterancesRouteToCameraNeverVoiceRecorder() {
        val back = call("open camera and start recording")!!
        assertEquals("camera_control", back.getString("name"))
        assertEquals("record_back", back.getJSONObject("arguments").getString("action"))
        assertEquals("video", back.getJSONObject("arguments").getString("mode"))

        val front = call("open front camera and start recording")!!
        assertEquals("camera_control", front.getString("name"))
        assertEquals("record_front", front.getJSONObject("arguments").getString("action"))
        assertEquals("video", front.getJSONObject("arguments").getString("mode"))
        assertEquals("front", front.getJSONObject("arguments").getString("lens"))

        val selfie = call("record a selfie video")!!
        assertEquals("camera_control", selfie.getString("name"))
        assertEquals("record_front", selfie.getJSONObject("arguments").getString("action"))

        // A camera command must never fall into choose_source.
        for (phrase in listOf(
            "open camera and start recording",
            "open front camera and start recording",
            "start recording with the rear camera"
        )) {
            val routed = call(phrase)!!
            assertFalse(
                routed.getString("name") == "control_voice_recorder" &&
                    routed.getJSONObject("arguments").optString("action") == "choose_source"
            )
        }

        // ToolRegistry also keeps camera_control and drops the recorder tool
        // for camera requests.
        val tools = ToolRegistry.subsetFor("open camera and start recording").map { it.name }
        assertTrue("camera_control" in tools)
        assertFalse("control_voice_recorder" in tools)

        val frontTools = ToolRegistry.subsetFor("open front camera and start recording")
            .map { it.name }
        assertTrue("camera_control" in frontTools)
        assertFalse("control_voice_recorder" in frontTools)

        // A plain generic recording still asks Voice Recorder vs Camera.
        val generic = call("start recording")!!
        assertEquals("control_voice_recorder", generic.getString("name"))
        assertEquals("choose_source", generic.getJSONObject("arguments").getString("action"))
    }

    @Test
    fun whatsAppRowNormalizationStripsEmojiAndSkipsNoiseRows() {
        assertEquals("krishna", WhatsAppRowSelector.normalizeTitle("  Krishna 😊  "))
        assertEquals("krishna", WhatsAppRowSelector.normalizeTitle("Krishna."))
        assertEquals("krishna kumar", WhatsAppRowSelector.normalizeTitle("Krishna   Kumar"))

        val rows = listOf(
            WhatsAppSearchRow(
                title = "Krishna 😊",
                subtitle = "You: hi",
                section = "Messages",
                viewId = "com.whatsapp:id/conversations_row_contact_name"
            ),
            WhatsAppSearchRow(
                title = "Krishna",
                subtitle = "You: hello there",
                section = "Chats",
                viewId = "com.whatsapp:id/conversations_row_contact_name"
            ),
            WhatsAppSearchRow(
                title = "Krishna",
                subtitle = "Krishna, Kumar, Ravi",
                section = "Chats",
                isGroup = true
            ),
            WhatsAppSearchRow(
                title = "Krishna",
                subtitle = "Channel updates",
                section = "Channels"
            )
        )
        // The group row and Messages/Channels rows are excluded, leaving the
        // direct "Chats" row.
        assertEquals(
            WhatsAppRowSelector.Selection.Exact(0),
            WhatsAppRowSelector.selectRows(rows, "Krishna")
        )
        val eligible = WhatsAppRowSelector.eligibleRows(rows)
        assertEquals(1, eligible.size)
        assertEquals("com.whatsapp:id/conversations_row_contact_name", eligible[0].viewId)

        // Emoji title still matches when it is the only direct row.
        val emojiOnly = listOf(
            WhatsAppSearchRow(title = "Krishna 😊", section = "Contacts on WhatsApp")
        )
        assertEquals(
            WhatsAppRowSelector.Selection.Exact(0),
            WhatsAppRowSelector.selectRows(emojiOnly, "Krishna")
        )

        // Group rows with participant lists are skipped; a direct chat's
        // "You: <message>" subtitle alone is not a group.
        assertTrue(WhatsAppRowSelector.isGroupRow("Krishna", "Krishna, Kumar, Ravi"))
        assertTrue(WhatsAppRowSelector.isGroupRow("Krishna", "You: hi, Kumar, Ravi"))
        assertFalse(WhatsAppRowSelector.isGroupRow("Krishna", "You: hi"))
        assertFalse(WhatsAppRowSelector.isGroupRow("Krishna", "online"))
    }

    @Test
    fun youtubeChannelArrivalUsesFreshChecksAndVideosNavigation() {
        // Fresh channel tree with tabs (no search field) confirms arrival.
        val freshTexts = listOf("VJ Siddhu Vlogs", "@vjsiddhuvlogs", "Home", "Videos", "Shorts")
        assertTrue(YouTubeChannelPage.arrivalConfirmed(freshTexts, false, null))
        // Jev profile check >= 0.70 confirms even when Accessibility markers lag.
        assertTrue(YouTubeChannelPage.arrivalConfirmed(listOf("VJ Siddhu Vlogs"), false, 0.70))
        assertTrue(YouTubeChannelPage.arrivalConfirmed(listOf("VJ Siddhu Vlogs"), false, 0.91))
        assertFalse(YouTubeChannelPage.arrivalConfirmed(listOf("VJ Siddhu Vlogs"), false, 0.69))
        // Stale search results (search field present) never confirm on text alone.
        assertFalse(YouTubeChannelPage.arrivalConfirmed(freshTexts, true, 0.50))

        // Arrival always resolves the Videos tab target for navigation.
        assertEquals("Videos", YouTubeChannelPage.videosTabText(freshTexts))
        assertTrue(YouTubeChannelPage.hasVideosTab(freshTexts))
        assertFalse(YouTubeChannelPage.hasVideosTab(listOf("Home", "Shorts", "Playlists")))
    }

    // ------------------------------------------- camera / WhatsApp / YouTube fixes

    @Test
    fun cameraThreeWayRoutingNeverAsksForCameraRecordAndPausesSilently() {
        // 1. Generic "start recording" with no medium asks Camera vs Recorder.
        val generic = call("start recording")!!
        assertEquals("control_voice_recorder", generic.getString("name"))
        assertEquals("choose_source", generic.getJSONObject("arguments").getString("action"))
        val generic2 = call("start a recording")!!
        assertEquals("choose_source", generic2.getJSONObject("arguments").getString("action"))

        // 2. "open camera and start recording" goes straight to Camera Video
        // mode, never choose_source, and silently enters PAUSED.
        val back = call("open camera and start recording")!!
        assertEquals("camera_control", back.getString("name"))
        val backArgs = back.getJSONObject("arguments")
        assertEquals("record_back", backArgs.getString("action"))
        assertEquals("video", backArgs.getString("mode"))
        val backRequest = CameraCommand.parseRequest("open camera and start recording")
        assertEquals(
            listOf(
                "open_camera", "select_video_mode", "verify_video_mode",
                "no_auto_record", "pause_silently"
            ),
            CameraCommand.preparationSteps(backRequest)
        )
        assertEquals(
            PillState.PAUSED,
            AutoPausePolicy.stateFor(AutoPauseTrigger.CAMERA_RECORDING)
        )
        assertFalse(
            AutoPausePolicy.shouldSpeakConfirmation(AutoPauseTrigger.CAMERA_RECORDING)
        )

        // 3. Front camera switches to Video mode FIRST, verifies it, then flips
        // to the front lens, re-verifies Video, never auto-taps Record, pauses.
        val front = call("open front camera and start recording")!!
        assertEquals("camera_control", front.getString("name"))
        val frontArgs = front.getJSONObject("arguments")
        assertEquals("record_front", frontArgs.getString("action"))
        assertEquals("video", frontArgs.getString("mode"))
        assertEquals("front", frontArgs.getString("lens"))
        val frontRequest = CameraCommand.parseRequest("open front camera and start recording")
        assertEquals(
            listOf(
                "open_camera", "select_video_mode", "verify_video_mode",
                "flip_front", "verify_video_mode", "no_auto_record", "pause_silently"
            ),
            CameraCommand.preparationSteps(frontRequest)
        )
        assertEquals(
            PillState.PAUSED,
            AutoPausePolicy.stateFor(AutoPauseTrigger.CAMERA_RECORDING)
        )
    }

    @Test
    fun ansariDoesNotResolveToKissahThroughKrishnaSrmAlias() {
        // Exact directory from the device: Kissah | kissah / krishna / krishna srm
        val entries = MyPeople.parse("Kissah | kissah / krishna / krishna srm")
        assertNull(
            "ansari must not resolve to Kissah, was ${MyPeople.resolve(entries, "ansari")}",
            MyPeople.resolve(entries, "ansari")
        )
        assertEquals("Kissah", MyPeople.resolve(entries, "krishna srm")?.contactName)
    }

    @Test
    fun whatsAppCallSearchesResolvedMyPeopleNameNotRawAlias() {
        val entries = MyPeople.parse(
            "Krishna | kissah / krishna | krishna@example.com\n" +
                "Jawan | jawan"
        )
        assertEquals(
            "Krishna",
            WhatsAppContactRouting.searchQuery("kissah", entries, fallbackName = "Kissah")
        )
        assertEquals(
            "Krishna",
            WhatsAppContactRouting.searchQuery("Krishna", entries, fallbackName = "Krishna")
        )
        assertEquals(
            "Jawan",
            WhatsAppContactRouting.searchQuery("jawan", entries, fallbackName = "Jawan")
        )
        assertFalse(
            WhatsAppContactRouting.searchQuery("kissah", entries, "Kissah")
                .equals("kissah", ignoreCase = true)
        )
    }

    @Test
    fun youtubeVideosTabBandIsStrictlyBelowSubscribeButton() {
        val subscribeBottom = 1000
        assertEquals(
            980..1240,
            YouTubeChannelPage.videosTabBand(subscribeBottom)
        )
        val tabs = listOf(
            // Home feed tab far above Subscribe must be ignored.
            YouTubeChannelPage.TabCandidate("Videos", top = 300, bottom = 380),
            // Filter chip just above the band must be ignored.
            YouTubeChannelPage.TabCandidate("Videos", top = 900, bottom = 950),
            // Channel tab directly below Subscribe wins.
            YouTubeChannelPage.TabCandidate("Home", top = 1000, bottom = 1080),
            YouTubeChannelPage.TabCandidate("Videos", top = 1000, bottom = 1080),
            YouTubeChannelPage.TabCandidate("Shorts", top = 1000, bottom = 1080),
            // Too far below the band must be ignored.
            YouTubeChannelPage.TabCandidate("Videos", top = 1400, bottom = 1480)
        )
        val chosen = YouTubeChannelPage.videosTabBelowSubscribe(tabs, subscribeBottom)
        assertNotNull(chosen)
        assertEquals("Videos", chosen!!.label)
        assertTrue(chosen.top in 1000..1080)

        // With no Videos tab in the band, nothing is returned (never a
        // full-screen scan or a Home-feed scroll fallback).
        val noBandMatch = listOf(
            YouTubeChannelPage.TabCandidate("Videos", top = 200, bottom = 280),
            YouTubeChannelPage.TabCandidate("Home", top = 1000, bottom = 1080),
            YouTubeChannelPage.TabCandidate("Videos", top = 1500, bottom = 1580)
        )
        assertEquals(
            null,
            YouTubeChannelPage.videosTabBelowSubscribe(noBandMatch, subscribeBottom)
        )
    }

    // ------------------------------------- real-device flight-log regressions

    @Test
    fun commandSplitterKeepsCameraRecordingUtterancesWhole() {
        val utterances = listOf(
            "open camera and start recording",
            "open camera and start recording.",
            "open front camera and start recording",
            "open back camera and start recording"
        )
        for (utterance in utterances) {
            assertEquals(listOf(utterance), CommandSplitter.split(utterance))
            val routed = call(utterance)!!
            assertEquals("camera_control", routed.getString("name"))
            val action = routed.getJSONObject("arguments").optString("action")
            assertFalse(action == "choose_source")
            assertFalse(routed.getString("name") == "control_voice_recorder")
        }
        // Front lens still carries the front record action.
        val front = call("open front camera and start recording")!!
        assertEquals("record_front", front.getJSONObject("arguments").getString("action"))
        // Non-camera chains keep splitting as before.
        assertEquals(
            2,
            CommandSplitter.split(
                "open whatsapp and send krishna saying ill be late on monday"
            ).size
        )
    }

    @Test
    fun whatsAppRowExtractionPrefersContactNameOverMessagePreviewAndDate() {
        val candidates = listOf(
            WhatsAppRowCandidate(
                text = "Unit 5 1. MEMS Technology 2. Bulk Micromachining Process",
                viewId = "com.whatsapp:id/single_msg_tv"
            ),
            WhatsAppRowCandidate(
                text = "10:42 AM",
                viewId = "com.whatsapp:id/conversations_row_date"
            ),
            WhatsAppRowCandidate(
                text = "",
                viewId = "com.whatsapp:id/contact_photo",
                contentDescription = "Kissah picture"
            ),
            WhatsAppRowCandidate(
                text = "Kissah",
                viewId = "com.whatsapp:id/conversations_row_contact_name"
            )
        )
        val extracted = WhatsAppRowSelector.extractTitle(candidates)
        assertNotNull(extracted)
        assertEquals("Kissah", extracted!!.title)
        assertTrue(extracted.viewId.endsWith("conversations_row_contact_name"))

        // Without the contact-name node, fall back to contact_photo's
        // contentDescription with the trailing " picture" removed.
        val photoOnly = candidates.filterNot {
            it.viewId.endsWith("conversations_row_contact_name")
        }
        val fromPhoto = WhatsAppRowSelector.extractTitle(photoOnly)
        assertEquals("Kissah", fromPhoto?.title)
        assertTrue(fromPhoto!!.viewId.endsWith("contact_photo"))

        // single_msg_tv and conversations_row_date are never row titles.
        val previewOnly = candidates.filter { c ->
            c.viewId.endsWith("single_msg_tv") ||
                c.viewId.endsWith("conversations_row_date")
        }
        assertNull(WhatsAppRowSelector.extractTitle(previewOnly))

        // Invisible formatting characters are normalised away.
        assertEquals("kissah", WhatsAppRowSelector.normalizeTitle("\u200BKissah\uFEFF "))
        assertEquals("kissah", WhatsAppRowSelector.normalizeTitle("\u200EKissah\u200F"))
    }

    @Test
    fun youtubePromoPolicyDetectsFullScreenPremiumOverlay() {
        val overlayTexts = listOf(
            "Boss fights without ad breaks on Premium",
            "Upgrade now for a levelled-up experience",
            "Try 1 month for ₹0",
            "Terms apply. Cancel at any time."
        )
        assertTrue(
            YouTubePromoPolicy.looksLikePromo(
                overlayTexts,
                searchVisible = false,
                hasCloseButton = true,
                hasDismissButton = false
            )
        )
        assertTrue(
            YouTubePromoPolicy.looksLikePromo(
                listOf("Premium", "No thanks"),
                searchVisible = false,
                hasCloseButton = false,
                hasDismissButton = true
            )
        )
        assertFalse(
            YouTubePromoPolicy.looksLikePromo(
                listOf("Videos", "Home", "Shorts"),
                searchVisible = true,
                hasCloseButton = false,
                hasDismissButton = false
            )
        )
    }

    @Test
    fun youtubeVideosTabPickerUsesRealTabRowAndIgnoresOldSubscribeBand() {
        // Exact tree from the channel page log (720x1600): Videos Button
        // [112,152][246,236] with TabLayout siblings Home/Playlists/Posts,
        // directly below Subscribe [28,68][692,138].
        val currentTree = listOf(
            YouTubeChannelPage.VideosTabCandidate(
                text = "",
                contentDescription = "Videos",
                className = "android.widget.Button",
                viewId = "com.google.android.youtube:id/tabs_bar_text_tab_view",
                left = 112, top = 152, right = 246, bottom = 236,
                clickable = true,
                inTabContainer = true,
                siblingLabels = listOf("Home", "Videos", "Playlists", "Posts")
            ),
            YouTubeChannelPage.VideosTabCandidate(
                text = "Videos",
                contentDescription = "",
                className = "android.widget.TextView",
                viewId = "com.google.android.youtube:id/text",
                left = 154, top = 173, right = 246, bottom = 215,
                clickable = false,
                inTabContainer = true,
                siblingLabels = listOf("Home", "Videos", "Playlists", "Posts")
            ),
            // Stray home-feed chip with the same word must not beat the tab row.
            YouTubeChannelPage.VideosTabCandidate(
                text = "Videos",
                contentDescription = "",
                className = "android.widget.TextView",
                viewId = "",
                left = 20, top = 900, right = 120, bottom = 948,
                clickable = false
            )
        )
        val picked = YouTubeChannelPage.pickVideosTab(currentTree, subscribeBottom = 138)
        assertNotNull(picked)
        assertEquals("Videos", picked!!.contentDescription)
        assertEquals(112, picked.left)
        assertEquals(236, picked.bottom)
        assertTrue(picked.clickable)
        assertTrue(picked.inTabContainer)
        assertTrue(picked.hasTabSiblings)

        // Videos tab far outside the old subscribeBottom-20..+240 band still
        // resolves because it is an exact tab-row node.
        val outsideOldBand = YouTubeChannelPage.VideosTabCandidate(
            text = "",
            contentDescription = "Videos",
            className = "android.widget.Button",
            viewId = "com.google.android.youtube:id/tabs_bar_text_tab_view",
            left = 112, top = 600, right = 246, bottom = 684,
            clickable = true,
            inTabContainer = true,
            siblingLabels = listOf("Home", "Videos", "Shorts", "Live")
        )
        val pickedOutside = YouTubeChannelPage.pickVideosTab(
            listOf(outsideOldBand),
            subscribeBottom = 100
        )
        assertNotNull(pickedOutside)
        assertEquals(600, pickedOutside!!.top)
        assertTrue(600 !in YouTubeChannelPage.videosTabBand(100))

        // Only exact normalized "Videos" matches are accepted.
        assertNull(
            YouTubeChannelPage.pickVideosTab(
                listOf(
                    YouTubeChannelPage.VideosTabCandidate(
                        text = "Videos and more",
                        contentDescription = "More videos",
                        className = "android.widget.TextView",
                        viewId = "",
                        top = 100, bottom = 150
                    )
                ),
                subscribeBottom = null
            )
        )
    }

    @Test
    fun youtubeRecentVideoRowIncludesTopUploadAndSkipsChipsAndBottomNav() {
        // Logged channel tree: tab bar bottom=236, bottom nav top=1490;
        // first real upload is [0,320][720,503], not below a 30% screen floor.
        val tabBottom = 236
        val navTop = 1490
        val minTop = tabBottom + 2
        assertTrue(YouTubeChannelPage.isVideosListRow(320, 503, minTop, navTop))
        assertTrue(YouTubeChannelPage.isVideosListRow(587, 770, minTop, navTop))
        // Channel header/Collaborations above the first row and tab row fail.
        assertFalse(YouTubeChannelPage.isVideosListRow(236, 320, minTop, navTop))
        assertFalse(YouTubeChannelPage.isVideosListRow(152, 236, minTop, navTop))
        // A card overlapping the bottom nav bar is rejected.
        assertFalse(YouTubeChannelPage.isVideosListRow(1410, 1590, minTop, navTop))
        // Sort chips Latest/Popular/Oldest are not video rows.
        assertTrue(YouTubeChannelPage.isVideosSortChip("Latest"))
        assertTrue(YouTubeChannelPage.isVideosSortChip("Popular"))
        assertTrue(YouTubeChannelPage.isVideosSortChip("Oldest"))
        assertTrue(YouTubeChannelPage.isVideosSortChip("Recently uploaded"))
        assertFalse(YouTubeChannelPage.isVideosSortChip("Dayangaram Official Teaser"))
    }

    @Test
    fun youtubeChannelCompoundLatestVideoStaysOneRecentCommand() {
        val utterance = "go to vj sidhu vlogs on youtube and play the latest video."
        assertEquals(listOf(utterance), CommandSplitter.split(utterance))
        val routed = call(utterance)!!
        assertEquals("youtube_channel", routed.getString("name"))
        val args = routed.getJSONObject("arguments")
        assertEquals("vj sidhu vlogs", args.getString("channel"))
        assertTrue(args.getBoolean("recent"))
        // The tail alone must never become a channel named "the".
        assertNull(YouTubeChannelCommand.parseRecent("play the latest video."))
    }

    @Test
    fun geminiExpandedHalfSheetGeometryRecognizesLiftedInput() {
        val screenHeight = 1600
        // Collapsed bottom bar from the flight log.
        assertFalse(GeminiExpandedInput.isAboveKeyboard(1441, 1525, screenHeight))
        assertFalse(GeminiExpandedInput.isLiftedHalfSheet(1441, 1525, screenHeight))
        // Expanded half-sheet after Stage 1 ([35,778][685,918]).
        assertTrue(GeminiExpandedInput.isAboveKeyboard(778, 918, screenHeight))
        assertTrue(GeminiExpandedInput.isLiftedHalfSheet(778, 918, screenHeight))
        // Invalid/empty bounds never count as expanded.
        assertFalse(GeminiExpandedInput.isAboveKeyboard(0, 0, screenHeight))
        assertFalse(GeminiExpandedInput.isLiftedHalfSheet(0, 0, screenHeight))
    }

    @Test
    fun playMusicRejectsRecentVideoRequestsEvenWithoutYoutubeWord() {
        val routed = call("play the recent video from vjc dublox")!!
        assertEquals("youtube_channel", routed.getString("name"))
        assertFalse(routed.getString("name") == "play_music")
        val args = routed.getJSONObject("arguments")
        assertEquals("vjc dublox", args.getString("channel"))
        assertTrue(args.getBoolean("recent"))

        // Explicit "in youtube" still goes through the channel-recent flow.
        val withYoutube = call("play the latest video from vjc dublox in youtube")!!
        assertEquals("youtube_channel", withYoutube.getString("name"))
        assertTrue(withYoutube.getJSONObject("arguments").getBoolean("recent"))

        val newest = call("play newest video from vjc dublox")!!
        assertEquals("youtube_channel", newest.getString("name"))
        assertTrue(newest.getJSONObject("arguments").getBoolean("recent"))
    }

    private data class WaTestNode(
        val id: String,
        val text: String = "",
        val desc: String = "",
        val children: List<WaTestNode> = emptyList()
    )

    @Test
    fun whatsAppRecursiveRowMatchingFindsNestedContactName() {
        val kissahRow = WaTestNode(
            id = "com.whatsapp:id/contact_row_container",
            children = listOf(
                WaTestNode(
                    id = "com.whatsapp:id/contact_photo",
                    desc = "Kissah picture"
                ),
                WaTestNode(
                    id = "com.whatsapp:id/row_inner_wrapper",
                    children = listOf(
                        WaTestNode(
                            id = "com.whatsapp:id/contact_name_wrapper",
                            children = listOf(
                                WaTestNode(
                                    id = "com.whatsapp:id/conversations_row_contact_name",
                                    text = "Kissah"
                                )
                            )
                        ),
                        WaTestNode(
                            id = "com.whatsapp:id/conversations_row_date",
                            text = "10:42 AM"
                        ),
                        WaTestNode(
                            id = "com.whatsapp:id/single_msg_tv",
                            text = "Unit 5 preview"
                        )
                    )
                )
            )
        )
        val otherRow = WaTestNode(
            id = "com.whatsapp:id/contact_row_container",
            children = listOf(
                WaTestNode(
                    id = "com.whatsapp:id/conversations_row_contact_name",
                    text = "Krishna"
                )
            )
        )
        val root = WaTestNode(
            id = "root",
            children = listOf(otherRow, kissahRow)
        )
        val matches = WhatsAppRowSelector.findContactResultRows(
            listOf(root),
            idSuffix = { it.id },
            textOf = { it.text },
            descriptionOf = { it.desc },
            childrenOf = { it.children },
            contactName = "Kissah"
        )
        assertEquals(1, matches.size)
        assertEquals("Kissah", matches[0].title)
        assertTrue(matches[0].container === kissahRow)

        // Preview/date nodes are never titles even if they contain the name.
        val previewOnly = WaTestNode(
            id = "com.whatsapp:id/contact_row_container",
            children = listOf(
                WaTestNode(id = "com.whatsapp:id/single_msg_tv", text = "Kissah"),
                WaTestNode(id = "com.whatsapp:id/conversations_row_date", text = "Kissah")
            )
        )
        assertTrue(
            WhatsAppRowSelector.findContactResultRows(
                listOf(previewOnly),
                idSuffix = { it.id },
                textOf = { it.text },
                descriptionOf = { it.desc },
                childrenOf = { it.children },
                contactName = "Kissah"
            ).isEmpty()
        )

        // Recent contact chips use recent_container/recent_contact_name.
        val recent = WaTestNode(
            id = "com.whatsapp:id/recent_container",
            desc = "Kissah",
            children = listOf(
                WaTestNode(
                    id = "com.whatsapp:id/recent_contact_name",
                    text = "Kissah"
                )
            )
        )
        val recentMatches = WhatsAppRowSelector.findRecentContactRows(
            listOf(recent),
            idSuffix = { it.id },
            textOf = { it.text },
            descriptionOf = { it.desc },
            childrenOf = { it.children },
            contactName = "Kissah"
        )
        assertEquals(1, recentMatches.size)
        assertTrue(recentMatches[0].container === recent)
    }
}
