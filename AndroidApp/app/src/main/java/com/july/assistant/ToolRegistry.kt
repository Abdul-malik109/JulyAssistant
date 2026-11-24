package com.july.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Single source of truth for the tools July can call.
 *
 * Add a tool here and implement it in AssistantService.executeAction(). The Groq
 * schema and the on-device Needle schema are generated from this list, so they can
 * never drift apart again.
 */
data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JSONObject,
    val baseRisk: Risk,
    val local: Boolean = true
)

object ToolRegistry {

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun tool(
        name: String,
        description: String,
        risk: Risk = Risk.AUTO,
        required: List<String> = emptyList(),
        local: Boolean = true,
        vararg properties: Pair<String, JSONObject>
    ): ToolSpec {
        val props = JSONObject()
        properties.forEach { (key, value) -> props.put(key, value) }
        val params = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("required", JSONArray(required))
        return ToolSpec(name, description, params, risk, local)
    }

    val ALL: List<ToolSpec> = listOf(
        tool(
            "open_app",
            "Launch any installed app by name. Examples: WhatsApp, Instagram, YouTube, Chrome, Camera, Settings.",
            required = listOf("app_name"),
            properties = arrayOf("app_name" to prop("string", "App name as spoken"))
        ),
        tool(
            "click_text",
            "Tap a contact, chat, button or visible text on the current screen.",
            required = listOf("text"),
            properties = arrayOf("text" to prop("string", "Exact text to tap"))
        ),
        tool(
            "type_text",
            "Type text into the currently focused text field on the current screen.",
            required = listOf("text"),
            properties = arrayOf("text" to prop("string", "Text to type"))
        ),
        tool(
            "send_whatsapp_message",
            "Send a WhatsApp text message to a contact. Use for commands like 'message Krishna on WhatsApp saying I will be late'.",
            risk = Risk.CONFIRM,
            required = listOf("contact", "message"),
            properties = arrayOf(
                "contact" to prop("string", "Contact or chat name"),
                "message" to prop("string", "The exact message to send")
            )
        ),
        tool(
            "call_contact",
            "Phone a contact by name or phone number.",
            risk = Risk.CONFIRM,
            required = listOf("name_or_number"),
            properties = arrayOf("name_or_number" to prop("string", "Contact name or number"))
        ),
        tool(
            "answer_call",
            "Answer the incoming phone call.",
            properties = emptyArray()
        ),
        tool(
            "decline_call",
            "Decline or end the current phone call.",
            properties = emptyArray()
        ),
        tool(
            "web_search",
            "Open a Google search for a query.",
            required = listOf("query"),
            properties = arrayOf("query" to prop("string", "What to search for"))
        ),
        tool(
            "youtube_search",
            "Search YouTube for a query.",
            required = listOf("query"),
            properties = arrayOf("query" to prop("string", "What to search for"))
        ),
        tool(
            "read_screen",
            "Read the visible text on the current screen aloud.",
            properties = arrayOf("max_lines" to prop("integer", "How many lines to read, default 5"))
        ),
        tool(
            "open_search_result",
            "Open the nth search result on the current screen (1 = first).",
            risk = Risk.CONFIRM,
            required = listOf("index"),
            properties = arrayOf("index" to prop("integer", "Result number starting at 1"))
        ),
        tool(
            "press_back",
            "Press the Android back button.",
            properties = emptyArray()
        ),
        tool(
            "go_home",
            "Go to the phone home screen.",
            properties = emptyArray()
        ),
        tool(
            "scroll_down",
            "Scroll the current screen down one page.",
            properties = emptyArray()
        )
    )

    private val byName: Map<String, ToolSpec> = ALL.associateBy { it.name }

    fun get(name: String): ToolSpec? = byName[name]

    fun exists(name: String): Boolean = byName.containsKey(name)

    /** OpenAI/Groq style tool schema. */
    fun groqJson(): JSONArray {
        val arr = JSONArray()
        ALL.forEach { spec ->
            arr.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("parameters", spec.parameters)
                    )
            )
        }
        return arr
    }

    /** Needle's statically-declared tool schema. */
    fun needleJson(onlyCore: Boolean = false): String {
        val arr = JSONArray()
        ALL.filter { it.local }
            .filter { !onlyCore || it.name in CORE }
            .forEach { spec ->
                arr.put(
                    JSONObject()
                        .put("name", spec.name)
                        .put("description", spec.description)
                        .put("parameters", spec.parameters)
                )
            }
        return arr.toString()
    }

    private val CORE = setOf("open_app", "click_text", "type_text", "send_whatsapp_message")
}
