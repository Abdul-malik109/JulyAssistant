package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolsTest {

    @Test
    fun agentToolsExist() {
        listOf(
            "ask_user", "send_message", "open_url",
            "read_form", "fill_form", "submit_form"
        ).forEach { name ->
            assertTrue("missing tool $name", ToolRegistry.exists(name))
        }
    }

    @Test
    fun sendingAndSubmittingAlwaysNeedConfirmation() {
        assertEquals(Risk.CONFIRM, ToolRegistry.get("send_message")!!.baseRisk)
        assertEquals(Risk.CONFIRM, ToolRegistry.get("submit_form")!!.baseRisk)
        assertEquals(Risk.CONFIRM, ToolRegistry.get("send_whatsapp_message")!!.baseRisk)
    }

    @Test
    fun askingAndFillingAreSafe() {
        assertEquals(Risk.AUTO, ToolRegistry.get("ask_user")!!.baseRisk)
        assertEquals(Risk.AUTO, ToolRegistry.get("read_form")!!.baseRisk)
        assertEquals(Risk.AUTO, ToolRegistry.get("fill_form")!!.baseRisk)
    }

    @Test
    fun messageToolRequiresTheThreeEssentials() {
        val params = ToolRegistry.get("send_message")!!.parameters
        val required = params.getJSONArray("required")
        val keys = (0 until required.length()).map { required.getString(it) }.toSet()
        assertEquals(setOf("app", "contact", "message"), keys)
    }
}
