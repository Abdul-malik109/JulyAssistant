package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandSplitterTest {

    @Test
    fun splitsThenChain() {
        val steps = CommandSplitter.split(
            "go to WhatsApp then click Krishna then send him the message"
        )
        assertEquals(3, steps.size)
        assertEquals("go to WhatsApp", steps[0])
        assertEquals("click Krishna", steps[1])
    }

    @Test
    fun splitsAndWhenBothSidesAreCommands() {
        val steps = CommandSplitter.split(
            "open whatsapp and send krishna saying ill be late on monday"
        )
        assertEquals(2, steps.size)
        assertEquals("open whatsapp", steps[0])
    }

    @Test
    fun splitsSearchThenSwitchToImages() {
        val steps = CommandSplitter.split(
            "search xyz in google and switch to images section"
        )
        assertEquals(2, steps.size)
        assertEquals("search xyz in google", steps[0])
        assertEquals("switch to images section", steps[1])
    }

    @Test
    fun keepsMessageBodyTogether() {
        val steps = CommandSplitter.split(
            "message krishna saying i will be late and tired"
        )
        assertEquals(1, steps.size)
    }

    @Test
    fun singleCommandIsUnchanged() {
        assertEquals(listOf("open Chrome"), CommandSplitter.split("open Chrome"))
    }
}
