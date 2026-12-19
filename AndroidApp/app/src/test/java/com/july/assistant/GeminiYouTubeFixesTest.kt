package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused regression tests for Gemini new-chat flow and YouTube Videos tab gate. */
class GeminiYouTubeFixesTest {

    private fun localCall(text: String): JSONObject? =
        LocalCommands.parse(text)
            ?.optJSONArray("function_calls")
            ?.optJSONObject(0)

    // ---------------------------------------------------------- Gemini new chat

    @Test
    fun geminiNewChatPhrasesStayOneAiCommandAndNeverGoogle() {
        val explicitGemini = "open a new chat in gemini and search what is meant by fiction"
        val bareOpen = "open a new chat and search what is meant by fiction"
        val bareStart = "start a new chat and find what is meant by fiction"

        for (utterance in listOf(explicitGemini, bareOpen, bareStart)) {
            assertEquals(
                "splitter must keep '$utterance' whole",
                listOf(utterance),
                CommandSplitter.split(utterance)
            )
            val parsed = AiAppCommand.parse(utterance)
            assertNotNull("parser must match '$utterance'", parsed)
            assertEquals("Gemini", parsed!!.appName)
            assertTrue(parsed.newChat)
            assertEquals("what is meant by fiction", parsed.query)

            val call = localCall(utterance)
            assertNotNull("local route must match '$utterance'", call)
            assertEquals("search_in_app", call!!.getString("name"))
            val args = call.getJSONObject("arguments")
            assertEquals("Gemini", args.getString("app_name"))
            assertEquals("what is meant by fiction", args.getString("query"))
            assertTrue(args.getBoolean("new_chat"))
        }

        // Explicit Gemini naming does not need foreground-AI fallback; bare
        // new-chat wording resolves the active AI app (Gemini default).
        assertFalse(AiAppCommand.parse(explicitGemini)!!.foregroundAi)
        assertTrue(AiAppCommand.parse(bareOpen)!!.foregroundAi)
        assertTrue(AiAppCommand.parse(bareStart)!!.foregroundAi)
        assertTrue(localCall(bareOpen)!!.getJSONObject("arguments").getBoolean("foreground_ai"))
        assertTrue(localCall(bareStart)!!.getJSONObject("arguments").getBoolean("foreground_ai"))
        assertFalse(
            localCall(explicitGemini)!!.getJSONObject("arguments").has("foreground_ai")
        )

        // Other Gemini new-chat ask verbs parse to Gemini new chat too.
        for (ask in listOf("ask", "explain", "tell me", "look up")) {
            val text = "start a new chat in gemini and $ask why the sky is blue"
            assertEquals(listOf(text), CommandSplitter.split(text))
            val req = AiAppCommand.parse(text)
            assertNotNull(text, req)
            assertEquals("Gemini", req!!.appName)
            assertTrue(req.newChat)
            assertEquals("why the sky is blue", req.query)
        }

        // Bare "new chat in gemini <query>" stays whole and routes to Gemini.
        val bareInGemini = "new chat in gemini what is gravity"
        assertEquals(listOf(bareInGemini), CommandSplitter.split(bareInGemini))
        val bareReq = AiAppCommand.parse(bareInGemini)!!
        assertEquals("Gemini", bareReq.appName)
        assertTrue(bareReq.newChat)
        assertEquals("what is gravity", bareReq.query)
    }

    @Test
    fun geminiNewChatUiPrefersDirectThenSidebarDrawerFallback() {
        val direct = GeminiNewChatUi.NodeInfo(
            viewIdResourceName = "",
            text = "",
            contentDescription = "New chat",
            className = "android.view.View",
            clickable = false,
            top = 100,
            bottom = 149,
            left = 542,
            right = 591
        )
        val sidebar = GeminiNewChatUi.NodeInfo(
            viewIdResourceName = "",
            text = "",
            contentDescription = "Open sidebar",
            className = "android.view.View",
            clickable = false,
            top = 100,
            bottom = 149,
            left = 46,
            right = 95
        )
        val drawerNewChat = GeminiNewChatUi.NodeInfo(
            text = "New chat",
            contentDescription = "",
            className = "android.widget.TextView",
            clickable = true,
            top = 320,
            bottom = 390,
            left = 40,
            right = 300
        )

        assertEquals(GeminiNewChatUi.Kind.DIRECT_NEW_CHAT, GeminiNewChatUi.classify(direct))
        assertEquals(GeminiNewChatUi.Kind.SIDEBAR_TOGGLE, GeminiNewChatUi.classify(sidebar))
        assertEquals(GeminiNewChatUi.Kind.DIRECT_NEW_CHAT, GeminiNewChatUi.classify(drawerNewChat))

        // Direct top-bar button wins over the sidebar toggle.
        val directPick = GeminiNewChatUi.pickFirstAction(listOf(sidebar, direct))
        assertNotNull(directPick)
        assertEquals(1, directPick!!.index)
        assertEquals(GeminiNewChatUi.Kind.DIRECT_NEW_CHAT, directPick.kind)
        assertEquals("New chat", directPick.label)

        // No direct button: sidebar toggle is the fallback action.
        val sidebarPick = GeminiNewChatUi.pickFirstAction(listOf(sidebar))
        assertNotNull(sidebarPick)
        assertEquals(0, sidebarPick!!.index)
        assertEquals(GeminiNewChatUi.Kind.SIDEBAR_TOGGLE, sidebarPick.kind)
        assertNull(GeminiNewChatUi.pick(listOf(sidebar), GeminiNewChatUi.Kind.DIRECT_NEW_CHAT))

        // Opened drawer exposes the "New chat" row as a direct action.
        val drawerPick = GeminiNewChatUi.pick(listOf(sidebar, drawerNewChat), GeminiNewChatUi.Kind.DIRECT_NEW_CHAT)
        assertNotNull(drawerPick)
        assertEquals(1, drawerPick!!.index)
        assertEquals("New chat", drawerPick.label)

        // Editable/search/hidden nodes are never New chat controls.
        val editable = direct.copy(editable = true)
        val hidden = direct.copy(visible = false)
        val search = direct.copy(contentDescription = "Search chats")
        val history = direct.copy(contentDescription = "New chat history")
        assertNull(GeminiNewChatUi.pick(listOf(editable, hidden, search, history), GeminiNewChatUi.Kind.DIRECT_NEW_CHAT))
    }

    // ---------------------------------------------------------- YouTube channel / Videos tab

    @Test
    fun youtubeRecentCompoundWithoutYoutubeWordStaysOneChannelCommand() {
        val fromClause = "go to VJ Siddhu Vlogs and play the recent video from VJ Siddhu Vlogs"
        assertEquals(listOf(fromClause), CommandSplitter.split(fromClause))
        val call = localCall(fromClause)!!
        assertEquals("youtube_channel", call.getString("name"))
        val args = call.getJSONObject("arguments")
        assertEquals("vj siddhu vlogs", args.getString("channel"))
        assertTrue(args.getBoolean("recent"))

        val onYoutube = "go to VJ Siddhu Vlogs on youtube and play the latest video."
        assertEquals(listOf(onYoutube), CommandSplitter.split(onYoutube))
        val args2 = localCall(onYoutube)!!.getJSONObject("arguments")
        assertEquals("vj siddhu vlogs", args2.getString("channel"))
        assertTrue(args2.getBoolean("recent"))

        // Plain "go to <channel> [on youtube]" opens the channel and Videos tab.
        for (plain in listOf(
            "go to VJ Siddhu Vlogs on youtube",
            "go to VJ Siddhu Vlogs channel on youtube",
            "go to VJ Siddhu Vlogs channel"
        )) {
            assertEquals(listOf(plain), CommandSplitter.split(plain))
            val plainCall = localCall(plain)!!
            assertEquals("youtube_channel", plainCall.getString("name"))
            val plainArgs = plainCall.getJSONObject("arguments")
            assertEquals("vj siddhu vlogs", plainArgs.getString("channel"))
            assertFalse(plainArgs.optBoolean("recent", false))
        }
        assertEquals(
            "VJ Siddhu Vlogs",
            YouTubeChannelCommand.parse("go to VJ Siddhu Vlogs on youtube")
        )
        assertEquals(
            "VJ Siddhu Vlogs",
            YouTubeChannelCommand.parseRecent(
                "go to VJ Siddhu Vlogs and play the recent video from VJ Siddhu Vlogs"
            )
        )
    }

    @Test
    fun youtubeVideosTabGateRejectsBodyHeadingAndRequiresPositiveProof() {
        // Home-body heading "Videos": exact word, not in tab row, no tab siblings.
        val bodyHeading = YouTubeChannelPage.VideosTabCandidate(
            text = "Videos",
            contentDescription = "",
            className = "android.widget.TextView",
            viewId = "com.google.android.youtube:id/text",
            top = 700,
            bottom = 748,
            left = 24,
            right = 160
        )
        assertFalse(YouTubeChannelPage.isRealChannelTab(bodyHeading))
        assertNull(YouTubeChannelPage.pickVideosTab(listOf(bodyHeading), subscribeBottom = 138))
        // A body heading plus the word Videos in labels is not proof.
        assertFalse(
            YouTubeChannelPage.isVideosTabVerified(
                listOf(bodyHeading),
                visibleLabels = listOf("Home", "Videos"),
                homeTabSelected = false
            )
        )
        // No selected tab, no sort chips: gate stays closed.
        assertFalse(
            YouTubeChannelPage.isVideosTabVerified(
                emptyList(),
                visibleLabels = listOf("Home", "Shorts", "Playlists"),
                homeTabSelected = false
            )
        )

        val realTab = YouTubeChannelPage.VideosTabCandidate(
            text = "",
            contentDescription = "Videos",
            className = "android.widget.Button",
            viewId = "com.google.android.youtube:id/tabs_bar_text_tab_view",
            left = 112,
            top = 152,
            right = 246,
            bottom = 236,
            clickable = true,
            selected = true,
            inTabContainer = true,
            siblingLabels = listOf("Home", "Videos", "Playlists", "Posts")
        )
        assertTrue(YouTubeChannelPage.isRealChannelTab(realTab))
        assertEquals(
            realTab,
            YouTubeChannelPage.pickVideosTab(listOf(bodyHeading, realTab), subscribeBottom = 138)
        )
        // Selected real Videos tab proves the gate.
        assertTrue(
            YouTubeChannelPage.isVideosTabVerified(
                listOf(realTab),
                visibleLabels = emptyList(),
                homeTabSelected = true
            )
        )
        // Unselected tab is accepted only via Videos-only sort chips with Home cleared.
        val unselected = realTab.copy(selected = false)
        assertTrue(
            YouTubeChannelPage.isVideosTabVerified(
                listOf(unselected),
                visibleLabels = listOf("Latest", "Popular", "Oldest"),
                homeTabSelected = false
            )
        )
        assertFalse(
            YouTubeChannelPage.isVideosTabVerified(
                listOf(unselected),
                visibleLabels = listOf("Latest", "Popular", "Oldest"),
                homeTabSelected = true
            )
        )
        assertTrue(YouTubeChannelPage.isVideosSortEvidence("Latest"))
        assertTrue(YouTubeChannelPage.isVideosSortEvidence("Popular"))
        assertTrue(YouTubeChannelPage.isVideosSortEvidence("Oldest"))
        assertFalse(YouTubeChannelPage.isVideosSortEvidence("Videos"))
        assertFalse(YouTubeChannelPage.isVideosSortEvidence("Home"))

        // Latest sort chip is tapped only when present and not already selected.
        assertTrue(YouTubeChannelPage.shouldTapLatestSort(listOf("Latest", "Popular"), false))
        assertFalse(YouTubeChannelPage.shouldTapLatestSort(listOf("Latest", "Popular"), true))
        assertFalse(YouTubeChannelPage.shouldTapLatestSort(listOf("Popular", "Oldest"), false))
    }
}
