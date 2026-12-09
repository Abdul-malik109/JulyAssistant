package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JevClientTest {

    // ---------------------------------------------------------------- Choice

    @Test
    fun parsesChoiceFromResultEnvelopeByLabel() {
        val root = JSONObject(
            """{"result":{"label":"Second","confidence":0.91,"reason":"Sharper"}}"""
        )
        val result = JevClient.parseChoice(root, listOf("First", "Second", "Third"))
        assertNotNull(result)
        assertEquals(1, result!!.index)
        assertEquals("Second", result.label)
        assertEquals(0.91, result.confidence, 0.001)
        assertEquals("Sharper", result.reason)
    }

    @Test
    fun parsesChoiceFromNumericWinnerOneBased() {
        val root = JSONObject("""{"data":{"winner":2}}""")
        val result = JevClient.parseChoice(root, listOf("A", "B", "C"))
        assertNotNull(result)
        assertEquals(1, result!!.index)
    }

    @Test
    fun parsesChoiceFromZeroBasedIndex() {
        val root = JSONObject("""{"output":{"index":2,"confidence":88}}""")
        val result = JevClient.parseChoice(root, listOf("A", "B", "C"))
        assertNotNull(result)
        assertEquals(2, result!!.index)
        assertEquals(0.88, result.confidence, 0.001)
    }

    @Test
    fun rejectsChoiceWithoutUsableAnswer() {
        assertNull(JevClient.parseChoice(JSONObject("{}"), listOf("A", "B")))
        assertNull(JevClient.parseChoice(null, listOf("A")))
    }

    // ---------------------------------------------------------------- Score

    @Test
    fun parsesScoreAsFraction() {
        assertEquals(0.82, JevClient.parseScore(JSONObject("""{"score":0.82}"""))!!, 0.001)
    }

    @Test
    fun parsesScoreAsPercentage() {
        assertEquals(0.75, JevClient.parseScore(JSONObject("""{"result":75}"""))!!, 0.001)
    }

    @Test
    fun clampsAndNormalisesConfidence() {
        assertEquals(1.0, JevClient.normalizeConfidence(140.0), 0.0)
        assertEquals(0.0, JevClient.normalizeConfidence(-3.0), 0.0)
        assertEquals(0.5, JevClient.normalizeConfidence(50.0), 0.0)
    }

    @Test
    fun parsesScoreFromText() {
        assertEquals(0.63, JevClient.parseScore(JSONObject("""{"answer":"0.63"}"""))!!, 0.001)
    }

    // ---------------------------------------------------------------- Noul

    @Test
    fun parsesNoulFromBooleansNumbersAndWords() {
        assertEquals(true, JevClient.parseNoul(JSONObject("""{"result":true}""")))
        assertEquals(false, JevClient.parseNoul(JSONObject("""{"answer":"no"}""")))
        assertEquals(true, JevClient.parseNoul(JSONObject("""{"decision":"allow"}""")))
        assertEquals(false, JevClient.parseNoul(JSONObject("""{"value":0}""")))
    }

    @Test
    fun parsesNoulFromScoreFallback() {
        assertEquals(true, JevClient.parseNoul(JSONObject("""{"score":0.9}""")))
        assertEquals(false, JevClient.parseNoul(JSONObject("""{"score":0.2}""")))
    }

    // ---------------------------------------------------------------- Box

    @Test
    fun parsesBoxFromObject() {
        val root = JSONObject(
            """{"result":{"box":{"top":0.1,"bottom":0.3,"left":0.2,"right":0.6}}}"""
        )
        val box = JevClient.parseBox(root)
        assertNotNull(box)
        assertTrue(box!!.normalized)
        assertEquals(0.1f, box.top, 0.001f)
        assertEquals(0.6f, box.right, 0.001f)
        assertTrue(box.looksUsable())
    }

    @Test
    fun parsesBoxFromTopBottomLeftRightArray() {
        val root = JSONObject("""{"box":[0.1,0.2,0.3,0.4]}""")
        val box = JevClient.parseBox(root)!!
        assertTrue(box.normalized)
        assertEquals(0.1f, box.top, 0.001f)
        assertEquals(0.4f, box.right, 0.001f)
    }

    @Test
    fun keepsPixelBoxAsNotNormalized() {
        val root = JSONObject("""{"box":[100,300,50,400]}""")
        val box = JevClient.parseBox(root)!!
        assertFalse(box.normalized)
        assertEquals(225f, box.centerX(0), 0.001f)
        assertEquals(200f, box.centerY(0), 0.001f)
    }

    @Test
    fun rejectsUnusableBox() {
        val root = JSONObject("""{"box":[0.5,0.2,0.6,0.1]}""")
        val box = JevClient.parseBox(root)!!
        assertFalse(box.looksUsable())
        assertNull(JevClient.parseBox(JSONObject("{}")))
    }

    @Test
    fun parsesBoxFromNestedBboxWithAlternateKeys() {
        val root = JSONObject(
            """{"data":{"bbox":{"y_min":0.0,"y_max":0.5,"x_min":0.25,"x_max":0.75}}}"""
        )
        val box = JevClient.parseBox(root)!!
        assertTrue(box.normalized)
        assertEquals(0.0f, box.top, 0.001f)
        assertEquals(0.75f, box.right, 0.001f)
    }

    @Test
    fun envelopeNamesAreAllAccepted() {
        for (key in listOf("result", "data", "output", "response", "answer")) {
            val root = JSONObject("{\"$key\":{\"label\":\"B\"}}")
            val result = JevClient.parseChoice(root, listOf("A", "B"))
            assertNotNull("$key envelope should parse", result)
            assertEquals(1, result!!.index)
        }
    }

    @Test
    fun hasNoKeyConfiguredInUnitTests() {
        // ApiKeys is not initialised with a Context here, so Jev must degrade.
        assertFalse(JevClient.configured())
        assertNull(JevClient.choose("q", listOf("a", "b"), "c"))
        assertNull(JevClient.locate("Locate", ByteArray(0)))
        assertNotNull(JevClient.parseBox(JSONObject("""{"box":[0,1,0,1]}""")))
    }
}
