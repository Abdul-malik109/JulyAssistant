package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused regression tests for Maps location resume and ChatGPT new_chat. */
class MapsChatGptFixesTest {

    private fun mapsRoute(text: String): JSONObject? =
        Batch3CommandRouter.route(text)
            ?.optJSONArray("function_calls")
            ?.optJSONObject(0)

    // ------------------------------------------------------------------ Maps phrasing

    @Test
    fun mapsParsesBroadRoutePhrasingVariants() {
        val variants = mapOf(
            "make a route to Chennai" to "Chennai",
            "give me the way for Trichy Junction" to "Trichy Junction",
            "navigate me to Chennai" to "Chennai",
            "find the way to Chennai" to "Chennai",
            "show me the way to Chennai" to "Chennai",
            "directions to Chennai" to "Chennai",
            "route to Chennai" to "Chennai",
            "start directions to Chennai" to "Chennai"
        )
        for ((phrase, expected) in variants) {
            val call = mapsRoute(phrase)
            assertNotNull("route failed for: $phrase", call)
            assertEquals(phrase, "navigate_to", call!!.getString("name"))
            val args = call.getJSONObject("arguments")
            assertEquals(phrase, expected, args.getString("destination"))
            assertFalse(phrase, args.has("origin"))
        }
    }

    @Test
    fun mapsRouteWithOriginStillParsesForBroadPhrasing() {
        val call = mapsRoute("make a route to Chennai from Trichy")!!
        assertEquals("navigate_to", call.getString("name"))
        val args = call.getJSONObject("arguments")
        assertEquals("Chennai", args.getString("destination"))
        assertEquals("Trichy", args.getString("origin"))
    }

    // ------------------------------------------------------------------ Maps location state / pending resume

    @Test
    fun mapsLocationStatusDistinguishesPermissionAndToggle() {
        assertEquals(
            MapsAssistant.LocationStatus.PERMISSION_DENIED,
            MapsAssistant.locationStatus(permissionGranted = false, locationEnabled = true)
        )
        assertEquals(
            MapsAssistant.LocationStatus.OFF,
            MapsAssistant.locationStatus(permissionGranted = true, locationEnabled = false)
        )
        assertEquals(
            MapsAssistant.LocationStatus.ON,
            MapsAssistant.locationStatus(permissionGranted = true, locationEnabled = true)
        )
    }

    @Test
    fun mapsNavigationUriEncodesDestinationDirectly() {
        assertEquals(
            "google.navigation:q=Chennai",
            MapsAssistant.navigationUri("Chennai")
        )
        assertEquals(
            "google.navigation:q=Trichy%20Junction",
            MapsAssistant.navigationUri("Trichy Junction")
        )
    }

    @Test
    fun mapsPendingDestinationResumesOnDoneOrLocationOn() {
        val pending = MapsAssistant.PendingNavigation(
            destination = "Chennai",
            waitingForStart = false
        )
        assertEquals(
            MapsAssistant.ResumeDecision.RESUME_NOW,
            MapsAssistant.resumeDecision(pending, "done", MapsAssistant.LocationStatus.ON)
        )
        assertEquals(
            MapsAssistant.ResumeDecision.RESUME_NOW,
            MapsAssistant.resumeDecision(pending, "location is on", MapsAssistant.LocationStatus.ON)
        )
        assertEquals(
            MapsAssistant.ResumeDecision.RESUME_NOW,
            MapsAssistant.resumeDecision(pending, "I turned it on", MapsAssistant.LocationStatus.ON)
        )
        assertEquals(
            MapsAssistant.ResumeDecision.RESUME_NOW,
            MapsAssistant.resumeDecision(pending, "turned location on", MapsAssistant.LocationStatus.ON)
        )
        assertEquals(
            MapsAssistant.ResumeDecision.RESUME_NOW,
            MapsAssistant.resumeDecision(pending, "ready", MapsAssistant.LocationStatus.ON)
        )
    }

    @Test
    fun mapsPendingStaysPausedWhileLocationStillOff() {
        val pending = MapsAssistant.PendingNavigation("Chennai")
        assertEquals(
            MapsAssistant.ResumeDecision.STAY_PAUSED,
            MapsAssistant.resumeDecision(pending, "done", MapsAssistant.LocationStatus.OFF)
        )
        assertEquals(
            MapsAssistant.ResumeDecision.STAY_PAUSED,
            MapsAssistant.resumeDecision(
                pending, "location is on", MapsAssistant.LocationStatus.PERMISSION_DENIED
            )
        )
        // "done" is still consumed as a resume attempt even if Location is off.
        assertTrue(MapsAssistant.isLocationResumePhrase("done"))
        assertTrue(MapsAssistant.isLocationResumePhrase("location is on"))
        assertFalse(MapsAssistant.isLocationResumePhrase("location is off"))
        assertFalse(MapsAssistant.isLocationResumePhrase("turn it off"))
        assertFalse(MapsAssistant.isLocationResumePhrase("open Gmail"))
    }

    @Test
    fun mapsWithoutPendingPendingOrOtherTextDoesNotResume() {
        assertEquals(
            MapsAssistant.ResumeDecision.NOT_RESUME,
            MapsAssistant.resumeDecision(null, "done", MapsAssistant.LocationStatus.ON)
        )
        val pending = MapsAssistant.PendingNavigation("Chennai")
        assertEquals(
            MapsAssistant.ResumeDecision.NOT_RESUME,
            MapsAssistant.resumeDecision(pending, "what is the news", MapsAssistant.LocationStatus.ON)
        )
        val waitingStart = MapsAssistant.PendingNavigation("Chennai", waitingForStart = true)
        assertEquals(
            MapsAssistant.ResumeDecision.NOT_RESUME,
            MapsAssistant.resumeDecision(waitingStart, "done", MapsAssistant.LocationStatus.ON)
        )
    }

    @Test
    fun mapsLocationPromptMentionsDestinationAndDone() {
        val off = MapsAssistant.locationOffSpeech("Chennai")
        assertTrue(off.contains("Chennai"))
        assertTrue(off.contains("done", ignoreCase = true))
        assertTrue(off.contains("location", ignoreCase = true))
        val denied = MapsAssistant.locationOffSpeech("Chennai", permissionDenied = true)
        assertTrue(denied.contains("permission", ignoreCase = true))
        assertTrue(denied.contains("done", ignoreCase = true))
        val still = MapsAssistant.locationStillOffSpeech("Chennai")
        assertTrue(still.contains("Chennai"))
        assertTrue(still.contains("done", ignoreCase = true))
        val timeout = MapsAssistant.locationUnavailableSpeech("Chennai")
        assertTrue(timeout.contains("Chennai"))
        assertTrue(timeout.contains("done", ignoreCase = true))
    }

    // ------------------------------------------------------------------ ChatGPT new_chat parsing

    @Test
    fun chatGptNewChatPhrasesParseWithCleanQuery() {
        val find = AiAppCommand.parse("open new chat in chatgpt and find Chennai weather")
        assertEquals("ChatGPT", find?.appName)
        assertEquals("Chennai weather", find?.query)
        assertTrue(find?.newChat == true)

        val search = AiAppCommand.parse("open new chat in chatgpt and search algorithms")
        assertEquals("ChatGPT", search?.appName)
        assertEquals("algorithms", search?.query)
        assertTrue(search?.newChat == true)

        val startAsk = AiAppCommand.parse("start a new chat in chatgpt and ask what is an API")
        assertEquals("ChatGPT", startAsk?.appName)
        assertEquals("what is an API", startAsk?.query)
        assertTrue(startAsk?.newChat == true)

        val bare = AiAppCommand.parse("new chat in chatgpt recursion")
        assertEquals("ChatGPT", bare?.appName)
        assertEquals("recursion", bare?.query)
        assertTrue(bare?.newChat == true)

        val forQuery = AiAppCommand.parse("start a new chat in chatgpt and search for biryani")
        assertEquals("ChatGPT", forQuery?.appName)
        assertEquals("biryani", forQuery?.query)
        assertTrue(forQuery?.newChat == true)
    }

    @Test
    fun chatGptNewChatRoutesThroughLocalCommandsAndStaysWholeInSplitter() {
        assertEquals(
            1,
            CommandSplitter.split("open new chat in chatgpt and find algorithms").size
        )
        assertEquals(
            1,
            CommandSplitter.split("start a new chat in chatgpt and search algorithms").size
        )
        assertEquals(
            1,
            CommandSplitter.split("new chat in chatgpt and ask what is an API").size
        )
        val parsed = LocalCommands.parse("open new chat in chatgpt and find algorithms")
            ?.getJSONArray("function_calls")
            ?.getJSONObject(0)
        assertNotNull(parsed)
        assertEquals("search_in_app", parsed!!.getString("name"))
        val args = parsed.getJSONObject("arguments")
        assertEquals("ChatGPT", args.getString("app_name"))
        assertEquals("algorithms", args.getString("query"))
        assertTrue(args.getBoolean("new_chat"))
    }

    @Test
    fun existingChatGptActiveChatParsingUnchanged() {
        val active = AiAppCommand.parse("open ChatGPT and search algorithms")
        assertEquals("ChatGPT", active?.appName)
        assertEquals("algorithms", active?.query)
        assertFalse(active?.newChat == true)

        // Gemini remains on its existing flow with the new_chat flag intact.
        val gemini = AiAppCommand.parse("open Gemini and search algorithms")
        assertEquals("Gemini", gemini?.appName)
        assertEquals("algorithms", gemini?.query)
        assertFalse(gemini?.newChat == true)
    }

    // ------------------------------------------------------------------ ChatGPT New chat node matching

    @Test
    fun chatGptNewChatMatchesDirectButtonByDescriptionTextOrId() {
        val descNode = ChatGptNewChatUi.NodeInfo(
            contentDescription = "New chat",
            clickable = true
        )
        assertEquals(ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT, ChatGptNewChatUi.classify(descNode))
        assertEquals(
            0,
            ChatGptNewChatUi.pick(listOf(descNode), ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT)?.index
        )

        val textNode = ChatGptNewChatUi.NodeInfo(text = "New conversation", clickable = true)
        assertEquals(ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT, ChatGptNewChatUi.classify(textNode))

        val idNode = ChatGptNewChatUi.NodeInfo(
            viewIdResourceName = "com.openai.chatgpt:id/new_chat_button"
        )
        assertEquals(ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT, ChatGptNewChatUi.classify(idNode))

        val composeNode = ChatGptNewChatUi.NodeInfo(
            contentDescription = "Start new chat",
            clickable = true
        )
        assertEquals(ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT, ChatGptNewChatUi.classify(composeNode))
    }

    @Test
    fun chatGptNewChatFallsBackToSidebarThenDrawerNewChat() {
        // Closed drawer layout: only the sidebar/menu button is visible.
        val closed = listOf(
            ChatGptNewChatUi.NodeInfo(text = "ChatGPT"),
            ChatGptNewChatUi.NodeInfo(contentDescription = "Open sidebar", clickable = true),
            ChatGptNewChatUi.NodeInfo(text = "Search chats", clickable = true),
            ChatGptNewChatUi.NodeInfo(
                viewIdResourceName = "com.openai.chatgpt:id/message_input",
                className = "android.widget.EditText",
                text = "New chat",
                editable = true
            )
        )
        assertNull(ChatGptNewChatUi.pick(closed, ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT))
        val sidebar = ChatGptNewChatUi.pick(closed, ChatGptNewChatUi.Kind.SIDEBAR_TOGGLE)
        assertNotNull(sidebar)
        assertEquals(1, sidebar?.index)
        assertEquals(sidebar, ChatGptNewChatUi.pickFirstAction(closed))

        // Opened drawer layout: New chat row becomes visible and wins.
        val opened = closed + ChatGptNewChatUi.NodeInfo(
            text = "New chat",
            clickable = true
        )
        val direct = ChatGptNewChatUi.pick(opened, ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT)
        assertNotNull(direct)
        assertEquals(4, direct?.index)
        assertEquals(direct, ChatGptNewChatUi.pickFirstAction(opened))
    }

    @Test
    fun chatGptNewChatIgnoresInputsAndSearchRows() {
        val unrelated = listOf(
            ChatGptNewChatUi.NodeInfo(text = "Search chats", clickable = true),
            ChatGptNewChatUi.NodeInfo(
                viewIdResourceName = "com.openai.chatgpt:id/message_input",
                className = "android.widget.EditText",
                text = "New chat",
                editable = true
            ),
            ChatGptNewChatUi.NodeInfo(text = "Chat history"),
            ChatGptNewChatUi.NodeInfo(text = "New chat", visible = false)
        )
        assertNull(ChatGptNewChatUi.pick(unrelated, ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT))
        assertNull(ChatGptNewChatUi.pick(unrelated, ChatGptNewChatUi.Kind.SIDEBAR_TOGGLE))
    }
}
