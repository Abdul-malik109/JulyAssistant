package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NamesTest {

    @Test
    fun normalizesPunctuationAndCase() {
        assertEquals("lakshman", Names.normalize("Laksh-man"))
        assertEquals("meeranair", Names.normalize("Meera  N.A.I.R"))
    }

    @Test
    fun hyphenatedContactMatchesSpokenName() {
        assertEquals(1.0, Names.score("Laksh-man", "lakshman"), 0.001)
    }

    @Test
    fun oneLetterAccentDifferenceStillMatches() {
        val score = Names.score("Laksh-man", "lakshmin")
        assertTrue("expected fuzzy hit, was $score", score >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun initialsWithSpacesMatch() {
        assertTrue(Names.score("Meera Nair", "meera n a i r") >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun surnameOnlyMatches() {
        assertTrue(Names.score("Meera Nair", "meera nair") >= Names.MATCH_THRESHOLD)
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
        assertEquals(0.0, Names.score("T", "arun"), 0.0)
        assertEquals(0.0, Names.score("EB", "arun"), 0.0)
    }

    @Test
    fun exactShortNameStillMatches() {
        assertEquals(1.0, Names.score("T", "t"), 0.001)
        assertEquals(1.0, Names.score("Arun", "arun"), 0.001)
    }

    @Test
    fun prefixMatchesListEverySai() {
        assertTrue(Names.score("Sai SRM", "sai") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Sai MGCV", "sai") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Sai CARE", "sai") >= Names.MATCH_THRESHOLD)
    }

    @Test
    fun unrelatedNameDoesNotMatchInsideLongPhoneticKey() {
        // "anusri venkatesh" -> nsrvnkts; "ansari" -> nsr. The short consonant
        // skeleton is a substring, but the names are unrelated.
        assertEquals(0.0, Names.score("anusri venkatesh", "ansari"), 0.0)
        assertEquals(0.0, Names.score("Kavya", "ansari"), 0.0)
    }

    @Test
    fun phoneticSpeechVariantsMatchSavedNames() {
        assertTrue(
            "expected phonetic hit, was ${Names.score("Karshan", "kassan")}",
            Names.score("Karshan", "kassan") >= Names.MATCH_THRESHOLD
        )
        assertTrue(Names.score("Karshan", "karshan") >= Names.MATCH_THRESHOLD)
        assertTrue(Names.score("Meera", "mira") >= Names.MATCH_THRESHOLD)
    }
}
