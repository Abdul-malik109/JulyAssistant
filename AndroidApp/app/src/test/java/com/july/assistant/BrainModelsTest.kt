package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainModelsTest {

    @Test
    fun openRouterKeepsOnlyFreeIdsInOrder() {
        val parsed = Brain.parseOpenRouterModels(
            """
            nvidia/nemotron-3-ultra-550b-a55b:free
            openai/gpt-4.1
            google/gemma-4-31b-it:free
            google/gemma-4-31b-it:free
            """.trimIndent()
        )
        assertEquals(
            listOf(
                "nvidia/nemotron-3-ultra-550b-a55b:free",
                "google/gemma-4-31b-it:free"
            ),
            parsed
        )
    }

    @Test
    fun openRouterChainIsCapped() {
        val raw = (1..12).joinToString("\n") { "model-$it:free" }
        assertEquals(8, Brain.parseOpenRouterModels(raw).size)
    }

    @Test
    fun geminiChainDeduplicatesAndCaps() {
        val raw = "gemini-2.5-flash\ngemini-2.5-flash\n" +
            (1..10).joinToString("\n") { "gemini-test-$it" }
        val parsed = Brain.parseGeminiModels(raw)
        assertEquals(6, parsed.size)
        assertEquals("gemini-2.5-flash", parsed.first())
    }

    @Test
    fun defaultsAreFreeAndNonEmpty() {
        assertTrue(Brain.DEFAULT_OPENROUTER_MODELS.isNotEmpty())
        assertTrue(Brain.DEFAULT_OPENROUTER_MODELS.all { it.endsWith(":free") })
        assertTrue(Brain.DEFAULT_GEMINI_MODELS.isNotEmpty())
        assertEquals(Brain.DEFAULT_GEMINI, Brain.DEFAULT_GEMINI_MODELS.first())
    }
}
