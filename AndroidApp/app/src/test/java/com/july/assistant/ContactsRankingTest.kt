package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsRankingTest {

    @Test
    fun tenDigitIndianNumberGetsCountryCode() {
        assertEquals("919876543210", ContactsHelper.normalizeNumber("98765 43210"))
    }

    @Test
    fun trunkZeroIsRemoved() {
        assertEquals("919876543210", ContactsHelper.normalizeNumber("09876543210"))
    }

    @Test
    fun explicitPlusIsTrusted() {
        assertEquals("14155550100", ContactsHelper.normalizeNumber("+1 415 555 0100"))
    }

    @Test
    fun alreadyPrefixedNumberIsUnchanged() {
        assertEquals("919876543210", ContactsHelper.normalizeNumber("+91 98765 43210"))
    }

    @Test
    fun shortNumberIsReturnedAsDigits() {
        assertEquals("12345", ContactsHelper.normalizeNumber("12345"))
    }

    @Test
    fun blankHasNoDigits() {
        assertEquals("", ContactsHelper.normalizeNumber("no number here"))
    }

    @Test
    fun twoClosePeopleAreAmbiguous() {
        val matches = listOf(
            ContactsHelper.Match("Krishna SRM", "+919000000001", 0.92),
            ContactsHelper.Match("Krishna Home", "+919000000002", 0.90)
        )
        assertTrue(ContactsHelper.isAmbiguous(matches))
    }

    @Test
    fun onePersonWithTwoNumbersIsNotAmbiguous() {
        val matches = listOf(
            ContactsHelper.Match("Amma", "+919000000003", 0.97),
            ContactsHelper.Match("Amma", "+919000000004", 0.96)
        )
        assertFalse(ContactsHelper.isAmbiguous(matches))
    }

    @Test
    fun clearWinnerIsNotAmbiguous() {
        val matches = listOf(
            ContactsHelper.Match("Amma", "+919000000003", 0.99),
            ContactsHelper.Match("Anand", "+919000000005", 0.55)
        )
        assertFalse(ContactsHelper.isAmbiguous(matches))
    }
}
