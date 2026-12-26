package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3ControlsTest {

    // --------------------------------------------------------- LocalCommands

    private fun firstCallName(text: String): String? =
        LocalCommands.parse(text)
            ?.optJSONArray("function_calls")
            ?.optJSONObject(0)
            ?.optString("name")

    @Test
    fun localCommandsParseInstantRepeatAndControls() {
        assertEquals("repeat_last", firstCallName("again"))
        assertEquals("repeat_last", firstCallName("do that again"))
        assertEquals("continue_more", firstCallName("a little more"))
        assertEquals("scroll_down", firstCallName("scroll down"))
        assertEquals("scroll_up", firstCallName("scroll up"))
        assertEquals("press_back", firstCallName("go back"))
        assertTrue(LocalCommands.isInterrupt("stop"))
    }

    // ------------------------------------------------------- 3-Tier Memory

    @Test
    fun memoryBufferTrimsRawTurnsAndBuildsRollingBullets() {
        val store = InMemoryFactStore(
            listOf(
                "User prefers Tamil and English replies",
                "User favorite music app is Echo Music",
                "User brother is Arun",
                "User works on Android Kotlin apps"
            )
        )
        val buffer = MemoryBuffer(maxRawTurns = 4, maxBullets = 3, factRetriever = store)

        for (i in 1..7) {
            buffer.recordTurn("User question number $i", "Assistant reply number $i")
        }

        // Tier 1 capped to 4 raw turns (8 messages).
        assertEquals(8, buffer.recentTurns().size)
        // Tier 2 capped to 3 rolling bullets.
        assertEquals(3, buffer.rollingBullets().size)

        // Tier 3 returns at most top 3 matching facts.
        val block = buffer.buildContextBlock("music app android tamil brother", maxFacts = 3)
        assertTrue(block.contains("Earlier summary:"))
        assertTrue(block.contains("Relevant saved facts:"))
        val factLines = block.substringAfter("Relevant saved facts:\n").lines()
        assertTrue(factLines.size in 1..3)
    }

    // ------------------------------------------------ StreamingActionParser

    @Test
    fun streamingActionParserEmitsActionsAsLinesArrive() {
        val parser = StreamingActionParser()

        // Split one JSON action across two chunks.
        assertTrue(parser.feed("{\"name\":\"scroll_down\",").isEmpty())
        val first = parser.feed("\"arguments\":{}}\n")
        assertEquals(1, first.size)
        assertEquals("scroll_down", first[0].name)

        // SSE prefix and ignored non-action lines.
        val second = parser.feed(
            "just thinking...\n" +
                "data: {\"tool\":\"press_back\",\"args\":{}}\n" +
                "data: [DONE]\n"
        )
        assertEquals(1, second.size)
        assertEquals("press_back", second[0].name)

        // Trailing line without newline comes out on flush().
        assertTrue(parser.feed("{\"name\":\"go_home\",\"arguments\":{}}").isEmpty())
        val tail = parser.flush()
        assertNotNull(tail)
        assertEquals("go_home", tail!!.name)
        assertNull(parser.flush())
    }

    // --------------------------------------------------- FrameChangeDetector

    @Test
    fun frameChangeDetectorSkipsUnchangedFrames() {
        val detector = FrameChangeDetector()
        val a = ByteArray(256) { it.toByte() }
        val aCopy = ByteArray(256) { it.toByte() }
        val b = ByteArray(256) { (255 - it).toByte() }

        assertTrue(detector.hasChanged(a))
        assertFalse(detector.hasChanged(aCopy))
        assertTrue(detector.hasChanged(b))
    }

    // --------------------------------------------------------- ProtectedApps

    @Test
    fun userExcludedAppsBlockCaptureAndCanBeRemoved() {
        val pkg = "com.example.secretbank"
        ProtectedApps.removeUserExcluded(pkg)
        assertFalse(ProtectedApps.isProtected(pkg))

        ProtectedApps.addUserExcluded(pkg)
        assertTrue(ProtectedApps.isProtected(pkg))

        ProtectedApps.removeUserExcluded(pkg)
        assertFalse(ProtectedApps.isProtected(pkg))
    }
}
