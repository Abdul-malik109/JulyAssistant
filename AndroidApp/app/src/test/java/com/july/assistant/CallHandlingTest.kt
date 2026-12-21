package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for phone-call handling: the strict 3-tier contact resolver
 * and the 0-token incoming-call grpriyar. Music/YouTube routing is asserted only
 * to prove it was not affected.
 */
class CallHandlingTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    private fun tool(text: String): String? = call(text)?.optString("name")

    private fun args(text: String) = call(text)?.optJSONObject("arguments")

    // ------------------------------------------------------------ 3-tier dialling

    @Test
    fun tierOnePrefersExactDisplayName() {
        val contacts = listOf(
            ContactsHelper.Match("Vikram", "+919000000001", 1.0),
            ContactsHelper.Match("Vikram Kumar", "+919000000002", 0.93)
        )
        val result = ContactsHelper.resolveCall("Vikram", contacts)
        assertEquals(ContactsHelper.CallTier.EXACT, result.tier)
        assertEquals("+919000000001", result.best?.number)
    }

    @Test
    fun tierOneAcceptsMyPeopleAliasExactly() {
        val contacts = listOf(
            ContactsHelper.Match("Vikram Kumar", "+919000000002", 0.80),
            ContactsHelper.Match("Vikramraj", "+919000000003", 0.80)
        )
        val result = ContactsHelper.resolveCall(
            spoken = "boss",
            contacts = contacts,
            exactNames = listOf("Vikram Kumar")
        )
        assertEquals(ContactsHelper.CallTier.EXACT, result.tier)
        assertEquals("+919000000002", result.best?.number)
    }

    @Test
    fun tierTwoUsesRecentCallerWhenSpeechIsCloseButNotExact() {
        val contacts = listOf(
            ContactsHelper.Match("Vikramraj", "+919000000003", 0.76)
        )
        val recent = listOf(
            ContactsHelper.Match("Vikram", "+919000000001")
        )
        val result = ContactsHelper.resolveCall(
            spoken = "vikran",
            contacts = contacts,
            recent = recent
        )
        assertEquals(ContactsHelper.CallTier.RECENT, result.tier)
        assertEquals("+919000000001", result.best?.number)
    }

    @Test
    fun tierTwoRejectsTwoEquallyStrongRecentCallers() {
        val recent = listOf(
            ContactsHelper.Match("Vikram", "+919000000001"),
            ContactsHelper.Match("Vikram", "+919000000004")
        )
        val result = ContactsHelper.resolveCall("vikram", emptyList(), recent)
        // Same name, two numbers: never silently pick one.
        assertEquals(ContactsHelper.CallTier.CANDIDATES, result.tier)
        assertTrue(result.matches.size >= 2)
    }

    @Test
    fun tierThreeReturnsAtMostThreeCandidates() {
        val contacts = listOf(
            ContactsHelper.Match("Arun SRM", "+919000000001", 0.90),
            ContactsHelper.Match("Arun Home", "+919000000002", 0.89),
            ContactsHelper.Match("Arun Office", "+919000000003", 0.88),
            ContactsHelper.Match("Arunan", "+919000000004", 0.86)
        )
        val result = ContactsHelper.resolveCall("arun", contacts)
        assertEquals(ContactsHelper.CallTier.CANDIDATES, result.tier)
        assertTrue(result.matches.size <= ContactsHelper.MAX_CALL_CANDIDATES)
        assertTrue(result.matches.isNotEmpty())
    }

    @Test
    fun unknownNameYieldsNoTier() {
        val result = ContactsHelper.resolveCall(
            "zzzz",
            listOf(ContactsHelper.Match("Vikram", "+919000000001", 1.0))
        )
        assertEquals(ContactsHelper.CallTier.NONE, result.tier)
        assertNull(result.best)
    }

    @Test
    fun blankQueryIsNeverDialled() {
        assertEquals(
            ContactsHelper.CallTier.NONE,
            ContactsHelper.resolveCall("   ", emptyList()).tier
        )
    }

    // ------------------------------------------------------- outgoing call routing

    @Test
    fun callNameRoutesToContactTool() {
        assertEquals("call_contact", tool("call Vikram"))
        assertEquals("vikram", args("call Vikram")?.optString("name_or_number"))
    }

    @Test
    fun callWithSimSlotCarriesSlotAndStripsItFromName() {
        val a = args("call Vikram from SIM 1")
        assertNotNull(a)
        assertEquals("vikram", a?.optString("name_or_number"))
        assertEquals(1, a?.optInt("sim"))
        assertEquals(2, args("call Vikram on SIM 2")?.optInt("sim"))
    }

    // ------------------------------------------------------- incoming call routing

    @Test
    fun attendCallRoutesToAnswer() {
        assertEquals("answer_call", tool("attend the call"))
        assertEquals("answer_call", tool("answer the call"))
        assertEquals("answer_call", tool("pick up"))
        assertEquals(false, args("attend the call")?.optBoolean("speaker"))
    }

    @Test
    fun attendOnSpeakerSetsSpeakerFlag() {
        assertEquals("answer_call", tool("attend the call and put it on speaker"))
        assertEquals(true, args("attend the call and put it on speaker")?.optBoolean("speaker"))
        assertEquals("answer_call", tool("answer on speaker"))
        assertEquals(true, args("answer on speaker")?.optBoolean("speaker"))
    }

    @Test
    fun cutCallRoutesToDecline() {
        assertEquals("decline_call", tool("cut the call"))
        assertEquals("decline_call", tool("decline the call"))
        assertEquals("decline_call", tool("reject the call"))
        assertEquals("decline_call", tool("hang up"))
    }

    @Test
    fun muteCallSilencesWithoutAnsweringOrDeclining() {
        assertEquals("silence_call", tool("mute the call"))
        assertEquals("silence_call", tool("silence the call"))
        assertEquals("silence_call", tool("silent the call"))
        assertEquals("silence_call", tool("mute ringtone"))
        assertEquals("silence_call", tool("stop ringing"))
    }

    // ------------------------------------------------------------ music untouched

    @Test
    fun musicRoutingIsUnchangedByCallWork() {
        assertEquals("play_music", tool("play god mode"))
        assertEquals("god mode", MusicRouting.parseYouTubeQuery("god mode").searchQuery)
    }
}
