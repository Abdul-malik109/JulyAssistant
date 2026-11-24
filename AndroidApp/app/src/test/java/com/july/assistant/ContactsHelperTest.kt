package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContactsHelperTest {

    private val matches = listOf(
        ContactsHelper.Match("Krishna SRM", "+919000000001"),
        ContactsHelper.Match("Krishna Home", "+919000000002"),
        ContactsHelper.Match("Amma", "+919000000003")
    )

    @Test
    fun picksExactName() {
        assertEquals("+919000000003", ContactsHelper.pick(matches, "Amma")?.number)
    }

    @Test
    fun picksPartialName() {
        assertEquals("+919000000002", ContactsHelper.pick(matches, "krishna home")?.number)
    }

    @Test
    fun picksWhenOnlySurnameSpoken() {
        assertEquals("+919000000003", ContactsHelper.pick(matches, "amma")?.number)
    }

    @Test
    fun returnsNullForUnknownName() {
        assertNull(ContactsHelper.pick(matches, "Ramesh"))
    }

    @Test
    fun returnsNullForBlankSpeech() {
        assertNull(ContactsHelper.pick(matches, "   "))
    }
}
