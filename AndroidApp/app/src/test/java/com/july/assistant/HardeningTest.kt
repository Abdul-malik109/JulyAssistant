package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the P1 hardening pass. */
class HardeningTest {

    // ---------------------------------------------------------------- chat apps

    @Test
    fun chatWithMoneyWordsIsNotTreatedAsAPaymentScreen() {
        val chat = listOf(
            "Krishna",
            "I will send money tomorrow, need your upi id",
            "ok",
            "Type a message"
        )
        val decision = ActionPolicy.classifyClick("com.whatsapp", "Krishna", chat)
        assertEquals(Risk.AUTO, decision.risk)
    }

    @Test
    fun chatStillBlocksASecretEntryScreen() {
        val chat = listOf("Enter PIN", "1", "2", "3", "4")
        val decision = ActionPolicy.classifyClick("com.whatsapp", "Krishna", chat)
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun bankPackageStillBlocksChatLikeText() {
        val texts = listOf("send money", "upi id", "Krishna")
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick("com.hdfcbank.mobilebanking", "Krishna", texts).risk
        )
    }

    @Test
    fun onlyChatPackagesGetTheAllowlist() {
        assertTrue(ActionPolicy.isChatApp("com.whatsapp"))
        assertTrue(ActionPolicy.isChatApp("com.google.android.apps.messaging"))
        assertFalse(ActionPolicy.isChatApp("com.hdfcbank.mobilebanking"))
        assertFalse(ActionPolicy.isChatApp(null))
    }

    // ---------------------------------------------------------------- notifications

    @Test
    fun shortCodeInsidePromoIsNotASecret() {
        assertFalse(
            NotificationPolicy.isSensitive(
                "com.example.shop", "Offer",
                "Use coupon code 583920 to save 20% today"
            )
        )
    }

    @Test
    fun multilineBigTextWithOtpIsSensitive() {
        assertTrue(
            NotificationPolicy.isSensitive(
                "com.example.bank", "Alert",
                "Your account was accessed\n482913 is your OTP\nDo not share it"
            )
        )
    }

    @Test
    fun bankSmsIsPrivate() {
        assertTrue(
            NotificationPolicy.isSensitiveMessage(
                "HDFC Bank", "Rs. 2,000.00 debited from a/c 1234 on 25-11-26"
            )
        )
    }

    @Test
    fun normalSmsCanBeRead() {
        assertFalse(
            NotificationPolicy.isSensitiveMessage(
                "Krishna", "Are we still meeting at 6? I will bring the notes."
            )
        )
    }

    @Test
    fun combineKeepsBothBigAndShortText() {
        val joined = NotificationPolicy.combine("", "Line one", "Line two")
        assertTrue(joined.contains("Line one"))
        assertTrue(joined.contains("Line two"))
    }

    // ---------------------------------------------------------------- finance drift

    @Test
    fun financeLookingLabelsAreDetected() {
        assertTrue(ProtectedApps.looksFinancial("Slice"))
        assertTrue(ProtectedApps.looksFinancial("Jupiter Money"))
        assertTrue(ProtectedApps.looksFinancial("KreditBee Loan"))
        assertFalse(ProtectedApps.looksFinancial("WhatsApp"))
        assertFalse(ProtectedApps.looksFinancial("Gallery"))
    }
}
