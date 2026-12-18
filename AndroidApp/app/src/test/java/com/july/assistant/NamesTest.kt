package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NamesTest {

    @Test
    fun normalizesPunctuationAndCase() {
        assertEquals("sudharson", Names.normalize("Sudhar-Son"))
        assertEquals("krishnasrm", Names.normalize("Krishna  S.R.M"))
    }

    @Test
    fun hyphenatedContactMatchesSpokenName() {
        assertEquals(1.0, Names.score("Sudhar-son", "sudharson"), 0.001)
    }

    @Test
    fun oneLetterAccentDifferenceStillMatches() {
        val score = Names.score("Sudhar-son", "sudharsan")
        assertTrue("expected fuzzy hit, was $score", score >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun initialsWithSpacesMatch() {
        assertTrue(Names.score("Krishna SRM", "krishna s r m") >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun surnameOnlyMatches() {
        assertTrue(Names.score("Krishna Home", "krishna home") >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun unrelatedNameIsRejected() {
        assertEquals(0.0, Names.score("Amma", "Ramesh"), 0.0)
    }

    @Test
    fun veryShortWordsDoNotFuzzyMatch() {
        assertEquals(0.0, Names.score("Sai SRM", "ra"), 0.0)
    }

    @Test
    fun oneLetterContactDoesNotMatchLongWords() {
        assertEquals(0.0, Names.score("T", "jawan"), 0.0)
        assertEquals(0.0, Names.score("EB", "jawan"), 0.0)
    }

    @Test
    fun exactShortNameStillMatches() {
        assertEquals(1.0, Names.score("T", "t"), 0.001)
        assertEquals(1.0, Names.score("Jawan", "jawan"), 0.001)
    }

    @Test
    fun prefixMatchesListEverySai() {
        assertTrue(Names.score("Sai SRM", "sai") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Sai MGCV", "sai") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Sai CARE", "sai") >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun unrelatedNameDoesNotMatchInsideLongPhoneticKey() {
        // "krishna srm" -> krsnsrm; "ansari" -> nsr. The short consonant
        // skeleton is a substring, but the names are unrelated.
        assertEquals(0.0, Names.score("krishna srm", "ansari"), 0.0)
        assertEquals(0.0, Names.score("Kissah", "ansari"), 0.0)
    }

    @Test
    fun phoneticVariantKissahMatchesKrishna() {
        assertTrue(
            "expected phonetic hit, was ${Names.score("Krishna", "kissah")}",
            Names.score("Krishna", "kissah") >= Names.MATCH_THRESHOLD
        )
        assertTrue(Names.score("Krishna", "krishnah") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Bharath", "barat") >= Names.MATCH_THRESHOLD)
    }
}
