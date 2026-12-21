package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormSessionTest {

    private val meera = Profile(
        id = "1",
        label = "Meera",
        name = "Meera",
        phone = "1234567890",
        email = "meera@example.com",
        address = "12 Lake Road",
        extras = mapOf("company" to "July Labs")
    )

    @Test
    fun profileFillsCoreFields() {
        assertEquals("Meera", meera.valueFor("Full name"))
        assertEquals("1234567890", meera.valueFor("Phone number"))
        assertEquals("meera@example.com", meera.valueFor("Email address"))
        assertEquals("12 Lake Road", meera.valueFor("Home address"))
    }

    @Test
    fun customFieldWinsOverCoreName() {
        assertEquals("July Labs", meera.valueFor("Company name"))
    }

    @Test
    fun unknownCompanyIsNotAnsweredWithThePersonsName() {
        val withoutCompany = meera.copy(extras = emptyMap())
        assertNull(withoutCompany.valueFor("Company name"))
        assertNull(withoutCompany.valueFor("College"))
    }

    @Test
    fun sessionFillsKnownFieldsAndQueuesTheRest() {
        val fields = listOf(
            FormField(0, "Name"),
            FormField(1, "Phone"),
            FormField(2, "Email"),
            FormField(3, "Company"),
            FormField(4, "City")
        )
        val session = FormSession(fields)
        val writable = session.plan(meera.copy(extras = emptyMap()))

        // City maps to the saved address, so only the company is unknown.
        assertEquals(4, writable.size)
        assertEquals("Meera", writable.first { it.first.index == 0 }.second)
        assertEquals("12 Lake Road", writable.first { it.first.index == 4 }.second)
        assertEquals(1, session.remaining())
        assertEquals("Company", session.nextMissing()?.label)
        assertNull(session.nextMissing())
    }

    @Test
    fun alreadyFilledFieldsAreSkipped() {
        val fields = listOf(FormField(0, "Name", filled = true), FormField(1, "Phone"))
        val session = FormSession(fields)
        val writable = session.plan(meera)
        assertEquals(1, writable.size)
        assertEquals(1, writable.first().first.index)
    }

    @Test
    fun secretFieldsAreNeverFilledOrAsked() {
        val fields = listOf(
            FormField(0, "Password"),
            FormField(1, "OTP"),
            FormField(2, "Card number"),
            FormField(3, "Name")
        )
        val session = FormSession(fields)
        val writable = session.plan(meera)
        assertEquals(1, writable.size)
        assertEquals(3, writable.first().first.index)
        assertNull(session.nextMissing())
    }

    @Test
    fun noProfileQueuesEverythingExceptSecrets() {
        val fields = listOf(FormField(0, "Name"), FormField(1, "OTP"))
        val session = FormSession(fields)
        val writable = session.plan(null)
        assertTrue(writable.isEmpty())
        assertEquals(1, session.remaining())
        assertNotNull(session.nextMissing())
        assertFalse(session.hasProfile)
    }
}
