package com.july.assistant

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryTest {

    @Test
    fun everyToolHasNameAndDescription() {
        assertTrue(ToolRegistry.ALL.size >= 15)
        ToolRegistry.ALL.forEach { spec ->
            assertTrue("empty name", spec.name.isNotBlank())
            assertTrue("empty description for ${spec.name}", spec.description.length > 10)
        }
    }

    @Test
    fun toolNamesAreUnique() {
        val names = ToolRegistry.ALL.map { it.name }
        assertEquals(names.size, names.distinct().size)
    }

    @Test
    fun requiredArgumentsExistInProperties() {
        ToolRegistry.ALL.forEach { spec ->
            val props = spec.parameters.getJSONObject("properties")
            val required = spec.parameters.getJSONArray("required")
            for (i in 0 until required.length()) {
                val key = required.getString(i)
                assertTrue(
                    "${spec.name} requires '$key' but does not declare it",
                    props.has(key)
                )
            }
        }
    }

    @Test
    fun schemaDeclaresObjectType() {
        ToolRegistry.ALL.forEach { spec ->
            assertEquals("object", spec.parameters.getString("type"))
        }
    }

    @Test
    fun groqSchemaWrapsEachToolInAFunctionObject() {
        val arr: JSONArray = ToolRegistry.groqJson()
        assertEquals(ToolRegistry.ALL.size, arr.length())
        val first = arr.getJSONObject(0)
        assertEquals("function", first.getString("type"))
        assertNotNull(first.getJSONObject("function").getString("name"))
    }

    @Test
    fun needleSchemaIsValidJsonWithNames() {
        val arr = JSONArray(ToolRegistry.needleJson())
        assertEquals(ToolRegistry.ALL.size, arr.length())
        for (i in 0 until arr.length()) {
            assertTrue(arr.getJSONObject(i).getString("name").isNotBlank())
        }
    }

    @Test
    fun needleCoreSchemaIsASubset() {
        val all = JSONArray(ToolRegistry.needleJson())
        val core = JSONArray(ToolRegistry.needleJson(onlyCore = true))
        assertTrue(core.length() in 1 until all.length())
        val allNames = (0 until all.length()).map { all.getJSONObject(it).getString("name") }.toSet()
        for (i in 0 until core.length()) {
            assertTrue(core.getJSONObject(i).getString("name") in allNames)
        }
    }

    @Test
    fun lookupRejectsUnknownTools() {
        assertEquals(null, ToolRegistry.get("format_phone"))
        assertTrue(!ToolRegistry.exists("rm_rf"))
        assertTrue(ToolRegistry.exists("open_app"))
    }

    @Test
    fun riskyToolsKeepTheirBaseRisk() {
        assertEquals(Risk.CONFIRM, ToolRegistry.get("send_whatsapp_message")!!.baseRisk)
        assertEquals(Risk.CONFIRM, ToolRegistry.get("call_contact")!!.baseRisk)
        assertEquals(Risk.CONFIRM, ToolRegistry.get("open_search_result")!!.baseRisk)
        assertEquals(Risk.AUTO, ToolRegistry.get("set_alarm")!!.baseRisk)
        assertEquals(Risk.AUTO, ToolRegistry.get("media_control")!!.baseRisk)
    }
}
