package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch3FeaturesTest {

    private fun call(text: String): JSONObject? =
        Batch3CommandRouter.route(text)
            ?.optJSONArray("function_calls")
            ?.optJSONObject(0)

    // ------------------------------------------------------------------ Maps

    @Test
    fun mapsMissingOriginDefaultsToCurrentLocation() {
        assertTrue(MapsAssistant.needsCurrentLocation(null))
        assertTrue(MapsAssistant.needsCurrentLocation(""))
        assertTrue(MapsAssistant.needsCurrentLocation("current location"))
        assertTrue(MapsAssistant.needsCurrentLocation("My Location"))
        assertFalse(MapsAssistant.needsCurrentLocation("Koramangala"))
    }

    @Test
    fun mapsGpsRetryAndTimeoutSpeechAreBoundedToFiveSeconds() {
        assertEquals(5_000L, MapsAssistant.GPS_TIMEOUT_MS)
        assertTrue(MapsAssistant.gpsRetryDelayMs(0) > 0L)
        assertTrue(MapsAssistant.gpsRetryDelayMs(3) > 0L)
        assertFalse(MapsAssistant.gpsTimedOut(4_999L))
        assertTrue(MapsAssistant.gpsTimedOut(5_000L))
        val speech = MapsAssistant.gpsTimeoutSpeech("Koramangala")
        assertTrue(speech.contains("five seconds"))
        assertTrue(speech.contains("Koramangala"))
        assertTrue(speech.contains("stopped", ignoreCase = true))
    }

    @Test
    fun mapsNavigateRouteIncludesOptionalOriginAndOmitsMissingOrigin() {
        val noOrigin = call("navigate to the airport")!!
        assertEquals("navigate_to", noOrigin.getString("name"))
        val args = noOrigin.getJSONObject("arguments")
        assertEquals("the airport", args.getString("destination"))
        assertFalse(args.has("origin"))

        val withOrigin = call("navigate to airport from my office")!!
        assertEquals("navigate_to", withOrigin.getString("name"))
        val args2 = withOrigin.getJSONObject("arguments")
        assertEquals("airport", args2.getString("destination"))
        assertEquals("office", args2.getString("origin"))
    }

    // ------------------------------------------------------------------ AI new chat

    @Test
    fun aiNewChatHonorsExplicitFlagAndPhrase() {
        assertTrue(AiAppCommand.newChatRequested(true, "explain recursion"))
        assertFalse(AiAppCommand.newChatRequested(false, "explain recursion"))
        assertTrue(AiAppCommand.newChatRequested(false, "explain recursion in a new chat"))
        // Existing AI parsing still sets the flag for explicit phrases.
        val parsed = AiAppCommand.parse("open ChatGPT and start a new chat and search algorithms")
        assertTrue(parsed?.newChat == true)
        assertEquals("algorithms", parsed?.query)
    }

    // ------------------------------------------------------------------ Social

    @Test
    fun socialParsesOpenSearchAndMessages() {
        assertEquals(
            SocialAppAssistant.Request(
                "Instagram", SocialAppAssistant.Action.OPEN
            ),
            SocialAppAssistant.parse("open Instagram")
        )
        assertEquals(
            SocialAppAssistant.Request(
                "Instagram", SocialAppAssistant.Action.SEARCH, "wallpapers"
            ),
            SocialAppAssistant.parse("open Instagram and search for wallpapers")
        )
        assertEquals(
            SocialAppAssistant.Request(
                "Facebook", SocialAppAssistant.Action.SEARCH, "cricket"
            ),
            SocialAppAssistant.parse("search for cricket on Facebook")
        )
        val msgs = SocialAppAssistant.parse("open Instagram messages")
        assertEquals("Instagram", msgs?.appName)
        assertEquals(SocialAppAssistant.Action.OPEN_MESSAGES, msgs?.action)
        val dms = SocialAppAssistant.parse("show my DMs on Instagram")
        assertEquals(SocialAppAssistant.Action.OPEN_MESSAGES, dms?.action)
        assertEquals("Instagram", dms?.appName)
        val chat = SocialAppAssistant.parse("open Facebook chats with Rahul")
        assertEquals(SocialAppAssistant.Action.OPEN_MESSAGES, chat?.action)
        assertEquals("Rahul", chat?.query)
        assertEquals("Messenger", SocialAppAssistant.parse("open Messenger")?.appName)
    }

    // ------------------------------------------------------------------ Browser

    @Test
    fun browserParsesSearchAndMultiTabActions() {
        val search = BrowserAssistant.parse("open Chrome and search for wallpapers")
        assertEquals("Chrome", search?.appName)
        assertEquals(BrowserAssistant.Action.SEARCH, search?.action)
        assertEquals("wallpapers", search?.query)

        val googleSearch = BrowserAssistant.parse("search for biryani in Google")
        assertEquals("Google", googleSearch?.appName)
        assertEquals("biryani", googleSearch?.query)

        val newTab = BrowserAssistant.parse("open a new tab in Chrome")
        assertEquals(BrowserAssistant.Action.NEW_TAB, newTab?.action)
        assertEquals("Chrome", newTab?.appName)

        val closeTab = BrowserAssistant.parse("close this tab")
        assertEquals(BrowserAssistant.Action.CLOSE_TAB, closeTab?.action)

        val next = BrowserAssistant.parse("switch to the next tab")
        assertEquals(BrowserAssistant.Action.NEXT_TAB, next?.action)

        val prev = BrowserAssistant.parse("go to the previous tab")
        assertEquals(BrowserAssistant.Action.PREVIOUS_TAB, prev?.action)

        val numbered = BrowserAssistant.parse("switch to tab 2 in Chrome")
        assertEquals(BrowserAssistant.Action.SWITCH_TAB, numbered?.action)
        assertEquals(2, numbered?.index)

        val named = BrowserAssistant.parse("switch to the wallpapers tab")
        assertEquals(BrowserAssistant.Action.SWITCH_TAB, named?.action)
        assertEquals("wallpapers", named?.target)
    }

    @Test
    fun browserDestructiveRequestsAreBlocked() {
        assertTrue(BrowserAssistant.isDestructiveRequest("clear Chrome history"))
        assertTrue(BrowserAssistant.isDestructiveRequest("clear browsing data in Chrome"))
        assertTrue(BrowserAssistant.isDestructiveRequest("delete Chrome cache"))
        assertFalse(BrowserAssistant.isDestructiveRequest("clear all recent apps"))
        assertFalse(BrowserAssistant.isDestructiveRequest("search for history in Chrome"))
        val blocked = BlockedRequests.check("clear Chrome history")
        assertEquals("browser_destructive", blocked?.kind)
        assertTrue(blocked?.speech?.contains("history", ignoreCase = true) == true)
    }

    // ------------------------------------------------------------------ Play Store

    @Test
    fun playStoreIsSearchOnlyAndForbidsInstallUpdateBuy() {
        val search = PlayStoreAssistant.parse("open Play Store and search for photo editor")
        assertEquals("Play Store", search?.appName)
        assertEquals("photo editor", search?.query)
        assertEquals(
            "spotify",
            PlayStoreAssistant.parse("search for spotify on Play Store")?.query
        )
        assertNull(PlayStoreAssistant.parse("open Play Store")?.query)
        assertFalse(PlayStoreAssistant.isForbiddenRequest("search for photo editor on Play Store"))
        assertTrue(PlayStoreAssistant.isForbiddenRequest("install WhatsApp"))
        assertTrue(PlayStoreAssistant.isForbiddenRequest("update Chrome"))
        assertTrue(PlayStoreAssistant.isForbiddenRequest("buy Minecraft on Play Store"))

        val blocked = BlockedRequests.check("install WhatsApp from Play Store")
        assertEquals("play_store_forbidden", blocked?.kind)
        assertTrue(blocked?.speech?.contains("install", ignoreCase = true) == true)

        val call = call("open Play Store and search for photo editor")!!
        assertEquals("search_in_app", call.getString("name"))
        assertEquals("Play Store", call.getJSONObject("arguments").getString("app_name"))
        assertEquals("photo editor", call.getJSONObject("arguments").getString("query"))
    }

    @Test
    fun actionPolicyHardBlocksPlayStoreInstallUpdateBuy() {
        assertTrue(ActionPolicy.isHardBlockedClick(PlayStoreAssistant.PACKAGE, "Install"))
        assertTrue(ActionPolicy.isHardBlockedClick(PlayStoreAssistant.PACKAGE, "Update now"))
        assertTrue(ActionPolicy.isHardBlockedClick(PlayStoreAssistant.PACKAGE, "Buy"))
        assertFalse(ActionPolicy.isHardBlockedClick(PlayStoreAssistant.PACKAGE, "Search"))
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick(PlayStoreAssistant.PACKAGE, "Install", emptyList()).risk
        )
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick(PlayStoreAssistant.PACKAGE, "Update", emptyList()).risk
        )
        assertEquals(
            Risk.AUTO,
            ActionPolicy.classifyClick(PlayStoreAssistant.PACKAGE, "Search", emptyList()).risk
        )
    }

    // ------------------------------------------------------------------ Food

    @Test
    fun foodAppsAreSearchOnlyAndForbidCartCheckoutPayOrder() {
        val swiggy = FoodOrderingAssistant.parse("open Swiggy and search for pizza")
        assertEquals("Swiggy", swiggy?.appName)
        assertEquals("pizza", swiggy?.query)
        val zomato = FoodOrderingAssistant.parse("search biryani on Zomato")
        assertEquals("Zomato", zomato?.appName)
        assertEquals("biryani", zomato?.query)
        assertFalse(FoodOrderingAssistant.isForbiddenRequest("search for pizza on Swiggy"))

        assertTrue(FoodOrderingAssistant.isForbiddenRequest("add pizza to cart on Swiggy"))
        assertTrue(FoodOrderingAssistant.isForbiddenRequest("place order on Zomato"))
        assertTrue(FoodOrderingAssistant.isForbiddenRequest("checkout on Swiggy"))
        assertTrue(FoodOrderingAssistant.isForbiddenRequest("pay on Swiggy"))

        val blocked = BlockedRequests.check("place order on Swiggy")
        assertEquals("food_forbidden", blocked?.kind)
        assertTrue(blocked?.speech?.contains("place an order", ignoreCase = true) == true)

        val call = call("open Swiggy and search for pizza")!!
        assertEquals("search_in_app", call.getString("name"))
        assertEquals("Swiggy", call.getJSONObject("arguments").getString("app_name"))
        assertEquals("pizza", call.getJSONObject("arguments").getString("query"))
    }

    @Test
    fun actionPolicyHardBlocksFoodCartCheckoutPayOrder() {
        val packages = listOf(FoodOrderingAssistant.SWIGGY, FoodOrderingAssistant.ZOMATO)
        for (pkg in packages) {
            for (label in listOf("Add to cart", "Checkout", "Place Order", "Pay")) {
                assertTrue("$pkg / $label", ActionPolicy.isHardBlockedClick(pkg, label))
                assertEquals(
                    Risk.BLOCK,
                    ActionPolicy.classifyClick(pkg, label, emptyList()).risk
                )
            }
            assertFalse(ActionPolicy.isHardBlockedClick(pkg, "Search"))
            assertEquals(
                Risk.AUTO,
                ActionPolicy.classifyClick(pkg, "Search", emptyList()).risk
            )
        }
    }

    // ------------------------------------------------------------------ Router & splitter

    @Test
    fun routerMapsSocialBrowserAndFoodToExpectedTools() {
        val social = call("open Instagram and search for wallpapers")!!
        assertEquals("search_in_app", social.getString("name"))
        assertEquals("Instagram", social.getJSONObject("arguments").getString("app_name"))
        assertEquals("wallpapers", social.getJSONObject("arguments").getString("query"))

        val messages = call("open Facebook messages")!!
        assertEquals("open_social_messages", messages.getString("name"))
        assertEquals("Facebook", messages.getJSONObject("arguments").getString("app_name"))

        val tab = call("open a new tab in Chrome")!!
        assertEquals("browser_tab", tab.getString("name"))
        assertEquals("new", tab.getJSONObject("arguments").getString("action"))

        val web = call("search for biryani in Google")!!
        assertEquals("web_search", web.getString("name"))
        assertEquals("Google", web.getJSONObject("arguments").getString("app"))
        assertEquals("biryani", web.getJSONObject("arguments").getString("query"))

        // Blocked spoken actions never produce a tool call.
        assertNull(Batch3CommandRouter.route("install WhatsApp from Play Store"))
        assertNull(Batch3CommandRouter.route("place order on Swiggy"))
        assertNull(Batch3CommandRouter.route("clear Chrome history"))
        assertNull(BlockedRequests.check("search pizza on Swiggy"))
        assertNull(BlockedRequests.check("yes"))
    }

    @Test
    fun commandSplitterKeepsBatch3OpenAndSearchWhole() {
        assertEquals(
            1,
            CommandSplitter.split("open Instagram and search for wallpapers").size
        )
        assertEquals(
            1,
            CommandSplitter.split("open Chrome and search for biryani").size
        )
        assertEquals(
            1,
            CommandSplitter.split("open Swiggy and search for pizza").size
        )
        assertEquals(
            1,
            CommandSplitter.split("open Play Store and search for photo editor").size
        )
        assertEquals(
            1,
            CommandSplitter.split("open Instagram and open messages").size
        )
    }

    @Test
    fun localCommandsStillDeclinesComplexSocialSearchAndRegistryHasBatch3Tools() {
        // Existing contract preserved; the router handles it after LocalCommands.
        assertNull(LocalCommands.parse("open Instagram and search for wallpapers"))

        val socialTool = ToolRegistry.get("open_social_messages")
        assertNotNull(socialTool)
        val tabTool = ToolRegistry.get("browser_tab")
        assertNotNull(tabTool)

        val searchProps = ToolRegistry.get("search_in_app")!!
            .parameters.getJSONObject("properties")
        assertTrue(searchProps.has("new_chat"))
        assertTrue(searchProps.has("read_answer"))
        assertTrue(
            ToolRegistry.get("navigate_to")!!
                .parameters.getJSONObject("properties").has("origin")
        )
        assertTrue(
            ToolRegistry.subsetFor("open Instagram messages")
                .any { it.name == "open_social_messages" }
        )
        assertTrue(
            ToolRegistry.subsetFor("open a new tab in Chrome")
                .any { it.name == "browser_tab" }
        )
    }
}
