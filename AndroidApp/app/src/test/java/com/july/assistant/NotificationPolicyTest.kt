package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPolicyTest {

    @Test
    fun otpNotificationIsSensitive() {
        assertTrue(
            NotificationPolicy.isSensitive(
                "com.example.mail", "Bank", "Your OTP is 482913. Do not share it."
            )
        )
    }

    @Test
    fun passwordNotificationIsSensitive() {
        assertTrue(
            NotificationPolicy.isSensitive(
                "com.instagram.android", "Instagram", "Your password was changed"
            )
        )
    }

    @Test
    fun bankPackageIsAlwaysSensitive() {
        assertTrue(
            NotificationPolicy.isSensitive("com.hdfcbank.mobilebanking", "HDFC", "Salary credited")
        )
    }

    @Test
    fun deliveryNotificationIsFine() {
        assertFalse(
            NotificationPolicy.isSensitive(
                "com.amazon.mShop.android.shopping", "Amazon",
                "Your order #1234 has been shipped"
            )
        )
    }

    @Test
    fun pinInsideAnotherWordIsNotSensitive() {
        assertFalse(
            NotificationPolicy.isSensitive(
                "com.example.fitness", "Gym", "New spinning class at 6 pm"
            )
        )
    }

    @Test
    fun shoppingNotificationIsFine() {
        assertFalse(
            NotificationPolicy.isSensitive(
                "com.example.shop", "Shop", "Sale ends tonight. Tap to browse."
            )
        )
    }

    @Test
    fun bareShortCodeWithoutContextIsSensitive() {
        assertTrue(NotificationPolicy.isSensitive("com.example.app", "Verify", "482913"))
    }

    @Test
    fun cleanCollapsesWhitespaceAndCapsLength() {
        val cleaned = NotificationPolicy.clean("hello\n\n  world   " + "x".repeat(300))
        assertTrue(cleaned.startsWith("hello world"))
        assertTrue(cleaned.length <= 160)
    }

    @Test
    fun summaryIncludesAppAndBody() {
        assertEquals(
            "Gmail: Weekly report is ready",
            NotificationPolicy.summary("Gmail", "Weekly report", "Weekly report is ready")
        )
    }
}
