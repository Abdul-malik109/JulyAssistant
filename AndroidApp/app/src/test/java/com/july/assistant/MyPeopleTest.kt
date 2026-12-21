package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class MyPeopleTest {

    @Test
    fun parsesNameAndAliases() {
        val people = MyPeople.parse("Priya | priya, pri k")
        assertEquals(1, people.size)
        assertEquals("Priya", people[0].contactName)
        assertEquals(listOf("priya", "pri k"), people[0].aliases)
    }

    @Test
    fun ignoresCommentsAndBlankLines() {
        val people = MyPeople.parse(
            """
            # my friends

            Sai SRM | sai srm, sai
            """.trimIndent()
        )
        assertEquals(1, people.size)
        assertEquals("Sai SRM", people[0].contactName)
    }

    @Test
    fun nameWithoutAliasesIsStillUsable() {
        val people = MyPeople.parse("Priya")
        assertEquals("Priya", people[0].contactName)
        assertEquals(emptyList<String>(), people[0].aliases)
    }
}
