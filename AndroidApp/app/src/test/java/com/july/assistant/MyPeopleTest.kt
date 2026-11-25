package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class MyPeopleTest {

    @Test
    fun parsesNameAndAliases() {
        val people = MyPeople.parse("Sudhar-son | sudharson, sudhar son")
        assertEquals(1, people.size)
        assertEquals("Sudhar-son", people[0].contactName)
        assertEquals(listOf("sudharson", "sudhar son"), people[0].aliases)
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
        val people = MyPeople.parse("Amma")
        assertEquals("Amma", people[0].contactName)
        assertEquals(emptyList<String>(), people[0].aliases)
    }
}
