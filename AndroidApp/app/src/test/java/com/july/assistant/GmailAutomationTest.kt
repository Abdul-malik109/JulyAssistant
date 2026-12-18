package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gmail automation regressions: spoken-address normalisation, the privacy
 * filter, ordinal/topic matching in the session cache, and 0-token routing.
 * Music, YouTube and phone-call routing are asserted only to prove they were
 * not disturbed.
 */
class GmailAutomationTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    private fun tool(text: String): String? = call(text)?.optString("name")
    private fun args(text: String) = call(text)?.optJSONObject("arguments")

    // ------------------------------------------------------- spoken addresses

    @Test
    fun spokenAddressWithAtTheRate() {
        assertEquals(
            "hiridikadersh@gmail.co.in",
            EmailHelper.normalizeSpokenEmail(
                "hiridikadersh at the rate gmail dot co dot in"
            )
        )
    }

    @Test
    fun spokenAddressWithPlainAt() {
        assertEquals(
            "hiridikadersh@gmail.co.in",
            EmailHelper.normalizeSpokenEmail("hiridikadersh at gmail dot co dot in")
        )
    }

    @Test
    fun spelledOutLocalPartCollapses() {
        assertEquals(
            "hiridikadersh@gmail.co.in",
            EmailHelper.normalizeSpokenEmail(
                "h-i-r-i-d-i-k-a-d-e-r-s-h at gmail.co.in"
            )
        )
    }

    @Test
    fun spacedLettersCollapse() {
        assertEquals(
            "drewmaxine72@gmail.com",
            EmailHelper.normalizeSpokenEmail(
                "d r e w m a x i n e 7 2 at gmail dot com"
            )
        )
    }

    @Test
    fun spokenAddressIsDetectedButNamesAreNot() {
        assertTrue(EmailHelper.looksSpokenEmail("Hiridik at the rate gmail dot com"))
        assertTrue(EmailHelper.looksSpokenEmail("boss@example.com"))
        assertFalse(EmailHelper.looksSpokenEmail("Hiridik"))
        assertTrue(EmailHelper.isEmail("hiridikadersh@gmail.co.in"))
        assertNull(EmailHelper.emailOrNull("Hiridik"))
    }

    // ------------------------------------------------------- privacy filtering

    @Test
    fun complianceFiltersBankAndOtpMail() {
        assertTrue(GmailPrivacy.isSensitive("HDFC Bank", "Your OTP is 123456"))
        assertTrue(GmailPrivacy.isSensitive("SBI", "Transaction alert"))
        assertTrue(
            GmailPrivacy.isSensitive("Google", "Security alert for your account")
        )
        assertTrue(
            GmailPrivacy.isSensitive("Payments", "UPI payment received")
        )
        assertTrue(
            GmailPrivacy.isSensitive("ICICI", "Reset your password now")
        )
    }

    @Test
    fun complianceKeepsOrdinaryMail() {
        assertFalse(GmailPrivacy.isSensitive("LinkedIn", "New jobs for you"))
        assertFalse(GmailPrivacy.isSensitive("Kumar", "Can we go out this weekend?"))
        assertFalse(
            GmailPrivacy.isSensitive("Hiridik", "Project update", "Please review the deck")
        )
    }

    // ------------------------------------------------------- session cache

    private fun seedCache() {
        GmailSessionCache.save(
            listOf(
                GmailSessionCache.Item(0, "LinkedIn", "Your application was viewed", "Recruiters looked at your profile"),
                GmailSessionCache.Item(0, "Kumar", "Can we go out this weekend?", "Shall we meet on Saturday evening?"),
                GmailSessionCache.Item(0, "Hiridik", "Project update", "The deck is ready for review")
            ),
            sensitiveCount = 2
        )
    }

    @Test
    fun ordinalMatchingFindsFirstAndLast() {
        seedCache()
        assertEquals(1, GmailSessionCache.resolve("first mail")?.index)
        assertEquals(3, GmailSessionCache.resolve("last one")?.index)
        assertEquals(2, GmailSessionCache.resolve("2nd email")?.index)
    }

    @Test
    fun topicMatchingFindsTheRightThread() {
        seedCache()
        val item = GmailSessionCache.resolve("the can we go out mail")
        assertEquals("Kumar", GmailSessionCache.cleanSender(item?.sender.orEmpty()))
        assertEquals("Can we go out this weekend?", item?.subject)
    }

    @Test
    fun senderMatchingAndGroupCounts() {
        seedCache()
        val fromHiridik = GmailSessionCache.resolveAll("Hiridik")
        assertEquals(1, fromHiridik.size)
        val groups = GmailSessionCache.groupCounts().toMap()
        assertEquals(1, groups["LinkedIn"])
        assertEquals(1, groups["Kumar"])
        assertEquals(2, GmailSessionCache.skippedCount())
    }

    @Test
    fun blankHintNeverMatches() {
        seedCache()
        assertNull(GmailSessionCache.resolve(""))
        assertNull(GmailSessionCache.resolve("   "))
    }

    // ------------------------------------------------------- local routing

    @Test
    fun unreadMailRoutesToSummary() {
        assertEquals("gmail_unread_summary", tool("check my gmail"))
        assertEquals("gmail_unread_summary", tool("any unread mail"))
        assertEquals("gmail_unread_summary", tool("summarise my inbox"))
    }

    @Test
    fun senderQuestionRoutesToSenderSummary() {
        assertEquals("gmail_sender_summary", tool("what is from Kumar"))
        assertEquals("gmail_sender_summary", tool("any mail from Kumar"))
        assertEquals("kumar", args("what is from Kumar")?.optString("sender_name"))
    }

    @Test
    fun callsAndMessagesAreNotMistakenForMail() {
        assertEquals("call_contact", tool("call Kumar"))
        assertTrue(tool("message Kumar saying hello") != "gmail_sender_summary")
        assertTrue(tool("whatsapp Kumar") != "gmail_sender_summary")
    }

    // ------------------------------------------------------- fallback drafting

    @Test
    fun fallbackFormalRepairsShorthand() {
        val text = EmailComposer.fallbackFormal("im free by 5 pm shall we go out tmrw")
        assertTrue(text.startsWith("I am free by 5 pm"))
        assertTrue(text.contains("tomorrow"))
        assertTrue(text.endsWith("."))
    }

    @Test
    fun composedReplyIsSplitIntoSubjectAndBody() {
        val (subject, body) = EmailComposer.parseComposed(
            "Subject: Weekend plans\n\nDear Kumar,\n\nI am free by 5 pm.\n\nBest regards",
            "Fallback"
        )
        assertEquals("Weekend plans", subject)
        assertTrue(body.contains("I am free by 5 pm"))
        assertFalse(body.contains("Subject:"))
    }

    // ------------------------------------------------------- untouched features

    @Test
    fun musicYouTubeAndCallLogicUnchanged() {
        assertEquals("god mode", MusicRouting.parseYouTubeQuery("god mode").searchQuery)
        assertEquals("play_music", tool("play god mode"))
        assertEquals("call_contact", tool("call Jawan"))
        assertEquals("answer_call", tool("attend the call"))
        assertEquals("silence_call", tool("mute the call"))
    }
}
