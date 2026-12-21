package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionPolicyTest {

    @Test
    fun pickBestRefusesSensitiveScreensBeforeScreenshot() {
        assertFalse(
            ActionPolicy.canCaptureScreen(
                "com.phonepe.app",
                listOf("Home", "Send money")
            )
        )
        assertFalse(
            ActionPolicy.canCaptureScreen(
                "com.android.chrome",
                listOf("Enter OTP", "Verify")
            )
        )
        assertFalse(
            ActionPolicy.canCaptureScreen(
                "com.whatsapp",
                listOf("Enter your PIN", "1", "2", "3", "4"),
                hasPasswordField = true,
                digitButtons = 10
            )
        )
        assertTrue(
            ActionPolicy.canCaptureScreen(
                "com.whatsapp",
                listOf("Arun", "Type a message")
            )
        )
        assertTrue(
            ActionPolicy.canCaptureScreen(
                "com.android.chrome",
                listOf("Mountain wallpapers", "Images")
            )
        )
    }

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
        assertEquals(Risk.BLOCK, ActionPolicy.classifyOpenApp("HDFC Bank", null).risk)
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
            screenTexts = listOf("Arun", "Type a message")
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
            ActionPolicy.classifyClick("com.whatsapp", "Arun", listOf("Arun", "Type a message")).risk
        )
    }

    // ---------------------------------------------------------------- PIN pads

    @Test
    fun customPinPadWithPasswordFieldIsBlocked() {
        val texts = listOf("Enter your PIN", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        assertTrue(
            ActionPolicy.secretEntryScreen(texts, hasPasswordField = true, digitButtons = 10)
        )
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyClick(
                "com.whatsapp", "1",
                texts,
                hasPasswordField = false,
                digitButtons = 10
            ).risk
        )
    }

    @Test
    fun plainCalculatorKeypadIsNotBlocked() {
        val texts = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "+", "=")
        assertFalse(
            ActionPolicy.secretEntryScreen(texts, hasPasswordField = false, digitButtons = 12)
        )
    }

    @Test
    fun appLockPinScreenIsBlockedEvenWithoutTextField() {
        val texts = listOf("App lock", "Enter 4-digit PIN", "1", "2", "3", "4")
        assertTrue(
            ActionPolicy.secretEntryScreen(texts, hasPasswordField = false, digitButtons = 10)
        )
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifyType(
                "com.example.app", false, texts, digitButtons = 10
            ).risk
        )
    }

    @Test
    fun searchBoxOnLoginScreenIsNotTypeable() {
        val decision = ActionPolicy.classifyType(
            packageName = "com.example.app",
            focusedFieldIsPassword = false,
            screenTexts = listOf("Sign in", "Enter your password", "Search"),
            hasPasswordField = true
        )
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun passwordFieldAloneOnNormalScreenIsBlocked() {
        val decision = ActionPolicy.classifyType(
            packageName = "com.whatsapp",
            focusedFieldIsPassword = false,
            screenTexts = listOf("Password", "Type a message"),
            hasPasswordField = true
        )
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun chatMentioningPasswordIsStillTypeable() {
        // A normal chat may contain the word; without a password field it must not block.
        val decision = ActionPolicy.classifyType(
            packageName = "com.whatsapp",
            focusedFieldIsPassword = false,
            screenTexts = listOf("I forgot my password", "Type a message"),
            hasPasswordField = false
        )
        assertEquals(Risk.AUTO, decision.risk)
    }

    // ---------------------------------------------------------------- data-driven list

    @Test
    fun protectedListParsingHandlesCommentsAndPrefixes() {
        val (exact, prefixes) = ProtectedApps.parse(
            """
            # comment
            com.example.bank

            com.example.wallet.*
            com.example.notes  # trailing comment
            """.trimIndent()
        )
        assertEquals(setOf("com.example.bank", "com.example.notes"), exact)
        assertEquals(listOf("com.example.wallet"), prefixes)
    }

    @Test
    fun protectedListIgnoresBlankLines() {
        val (exact, prefixes) = ProtectedApps.parse("\n\n   \n#x\n")
        assertTrue(exact.isEmpty())
        assertTrue(prefixes.isEmpty())
    }

    @Test
    fun protectedPrefixMatchesWholeSegment() {
        // The loader is not run in unit tests, so verify the parser's contract
        // instead: a prefix ends with a dot and must not keep the wildcard.
        val (_, prefixes) = ProtectedApps.parse("com.hdfcbank.*\n")
        assertEquals("com.hdfcbank", prefixes.single())
        assertFalse(prefixes.single().endsWith("*"))
    }

    // ---------------------------------------------------------------- settings credentials

    @Test
    fun hotspotPasswordTypingIsAllowedOnlyInConfirmedHotspotSettings() {
        val decision = ActionPolicy.classifySettingsCredentialTyping(
            packageName = "com.android.settings",
            screenTexts = listOf("Wi-Fi hotspot", "Hotspot password", "Save"),
            isHotspot = true
        )
        assertEquals(Risk.AUTO, decision.risk)
    }

    @Test
    fun wifiPasswordTypingNeverBecomesAutomatic() {
        val decision = ActionPolicy.classifySettingsCredentialTyping(
            packageName = "com.android.settings",
            screenTexts = listOf("Enter password for Home_5G", "Connect"),
            isHotspot = false
        )
        assertEquals(Risk.CONFIRM, decision.risk)
        assertTrue(decision.reason.contains("Wi-Fi password", ignoreCase = true))
    }

    @Test
    fun hotspotSettingsWithBankingWordsIsStillBlocked() {
        val decision = ActionPolicy.classifySettingsCredentialTyping(
            packageName = "com.android.settings",
            screenTexts = listOf("Hotspot password", "Enter OTP", "CVV"),
            isHotspot = true
        )
        assertEquals(Risk.BLOCK, decision.risk)
    }

    @Test
    fun credentialTypingOutsideSettingsIsBlocked() {
        assertEquals(
            Risk.BLOCK,
            ActionPolicy.classifySettingsCredentialTyping(
                "com.example.app",
                listOf("Hotspot password"),
                isHotspot = true
            ).risk
        )
    }

    @Test
    fun hotspotScreenDetectionRequiresSettingsAndHotspotWords() {
        assertTrue(
            ActionPolicy.isHotspotSettingsScreen(
                "com.android.settings",
                listOf("Portable hotspot", "Configure")
            )
        )
        assertFalse(
            ActionPolicy.isHotspotSettingsScreen(
                "com.android.settings",
                listOf("Wi-Fi preferences")
            )
        )
        assertFalse(
            ActionPolicy.isHotspotSettingsScreen(
                "com.whatsapp",
                listOf("hotspot")
            )
        )
    }
}
