package com.july.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistrySubsetTest {

    private fun names(command: String) = ToolRegistry.subsetFor(command).map { it.name }

    @Test
    fun alwaysIncludesAskUser() {
        assertTrue(names("what is the time").contains("ask_user"))
    }

    @Test
    fun whatsappCommandGetsMessagingToolsOnly() {
        val tools = names("send a whatsapp message to priya saying I am late")
        assertTrue(tools.contains("send_whatsapp_message"))
        assertTrue(tools.contains("send_message"))
        assertFalse(tools.contains("set_alarm"))
    }

    @Test
    fun alarmCommandGetsClockTools() {
        val tools = names("set an alarm for 6 30 am")
        assertTrue(tools.contains("set_alarm"))
        assertTrue(tools.contains("set_timer"))
        assertFalse(tools.contains("send_whatsapp_message"))
    }

    @Test
    fun navigationCommandGetsMapsTool() {
        val tools = names("navigate to the nearest petrol pump")
        assertTrue(tools.contains("navigate_to"))
    }

    @Test
    fun subsetIsMuchSmallerThanEverything() {
        val tools = names("play some music")
        assertTrue(tools.size < ToolRegistry.ALL.size)
        assertTrue(tools.size >= 5)
    }
}
