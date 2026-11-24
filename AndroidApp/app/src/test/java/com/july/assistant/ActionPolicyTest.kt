package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionPolicyTest {

    @Test
    fun paymentAppsAreSensitive() {
        assertTrue(ActionPolicy.isSensitivePackage("com.phonepe.app"))
        assertTrue(ActionPolicy.isSensitivePackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(ActionPolicy.isSensitivePackage("com.some.bank.app"))
        assertFalse(ActionPolicy.isSensitivePackage("com.whatsapp"))
    }

    @Test
    fun openingPaymentAppIsBlocked() {
        assertEquals(Risk.BLOCK, ActionPolicy.classifyOpenApp("PhonePe", "com.phonepe.app").risk)
        assertEquals(Risk.BLOCK, ActionPolicy.classifyOpenApp("Google Pay", null).risk)
        assertEquals(Risk.AUTO, ActionPolicy.classifyOpenApp("WhatsApp", "com.whatsapp").risk)
    }

    @Test
    fun typingIntoPasswordFieldIsBlocked() {
        val decision = ActionPolicy.classifyType(
            packageName = "com.whatsapp",
            focusedFieldIsPassword = true,
            screenTexts = listOf("Type a message")
        )
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun typingIntoNormalFieldIsAllowed() {
        val decision = ActionPolicy.classifyType(
            packageName = "com.whatsapp",
            focusedFieldIsPassword = false,
            screenTexts = listOf("Krishna", "Type a message")
        )
        assertEquals(Risk.AUTO, decision.risk)
    }

    @Test
    fun typingOnOtpScreenIsBlocked() {
        val decision = ActionPolicy.classifyType(
            packageName = "com.android.chrome",
            focusedFieldIsPassword = false,
            screenTexts = listOf("Enter OTP", "Verify")
        )
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun payButtonIsBlocked() {
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick("com.android.chrome", "Pay now", emptyList()).risk
        )
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick("com.android.chrome", "Pay ₹499", emptyList()).risk
        )
    }

    @Test
    fun destructiveActionsNeedConfirmation() {
        assertEquals(
            Risk.CONFIRM,
            ActionPolicy.classifyClick("com.android.settings", "Uninstall", emptyList()).risk
        )
        assertEquals(
            Risk.CONFIRM,
            ActionPolicy.classifyClick("com.android.settings", "Allow", emptyList()).risk
        )
    }

    @Test
    fun normalTapIsAllowed() {
        assertEquals(
            Risk.AUTO,
            ActionPolicy.classifyClick("com.whatsapp", "Krishna", listOf("Krishna", "Type a message")).risk
        )
    }
}
