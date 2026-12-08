package com.july.assistant

/**
 * Pure helpers for the universal Bring-Your-Own-Key slots.
 *
 * Keeping detection and URL normalisation here (rather than in the network
 * code) makes them easy to unit-test and impossible for the three wire formats
 * to drift apart. No Android types are used.
 */
enum class ApiFormat(val id: String, val label: String) {
    OPENAI("openai", "OpenAI-Compatible"),
    ANTHROPIC("anthropic", "Anthropic"),
    GEMINI("gemini", "Google Gemini");

    companion object {
        fun parse(raw: String?): ApiFormat? = values().firstOrNull {
            it.id.equals(raw?.trim(), ignoreCase = true)
        }

        /** A pasted key tells us the format before the user picks one. */
        fun detect(key: String): ApiFormat = when {
            key.startsWith("sk-ant-", ignoreCase = true) -> ANTHROPIC
            key.startsWith("AIza", ignoreCase = true) -> GEMINI
            else -> OPENAI
        }

        /** Sensible free-tier base URL for a key prefix. */
        fun defaultBase(key: String): String = when {
            key.startsWith("sk-ant-", ignoreCase = true) -> "https://api.anthropic.com/v1"
            key.startsWith("AIza", ignoreCase = true) ->
                "https://generativelanguage.googleapis.com/v1beta"
            key.startsWith("gsk_", ignoreCase = true) -> "https://api.groq.com/openai/v1"
            key.startsWith("sk-or-", ignoreCase = true) -> "https://openrouter.ai/api/v1"
            key.startsWith("sk-proj-", ignoreCase = true) -> "https://api.openai.com/v1"
            key.startsWith("sk-", ignoreCase = true) -> "https://api.openai.com/v1"
            else -> "https://api.groq.com/openai/v1"
        }
    }
}

object Byok {

    /**
     * Turns anything the user pasted into a clean base URL. Handles a trailing
     * slash, a full chat/messages/generateContent endpoint, query strings and a
     * copied Gemini "models/…:generateContent" path, because those are the
     * usual causes of a mysterious 404.
     */
    fun normalizeBaseUrl(raw: String): String {
        var url = raw.trim()
        if (url.isEmpty()) return url
        url = url.substringBefore("?")
        url = url.substringBefore("#")
        url = url.trimEnd('/')
        // Full Gemini route: .../v1beta/models/gemini-x:generateContent
        url = Regex("/models/[^/]+:(?:generateContent|streamGenerateContent)$")
            .replace(url, "")
        url = url.removeSuffix("/chat/completions")
        url = url.removeSuffix("/messages")
        url = url.removeSuffix("/completions")
        url = url.removeSuffix("/audio/transcriptions")
        url = url.removeSuffix("/audio/speech")
        url = url.removeSuffix("/models")
        url = url.trimEnd('/')
        return url
    }

    /** Adds the provider route to a normalised base URL. */
    fun join(base: String, route: String): String =
        normalizeBaseUrl(base).trimEnd('/') + "/" + route.trimStart('/')

    /** Free-text model list: one per line, comma or semicolon separated. */
    fun parseModelChain(
        primary: String,
        fallbacks: String,
        fallbackDefault: String = "openai/gpt-oss-120b"
    ): List<String> {
        val all = (listOf(primary) + fallbacks.split('\n', ',', ';'))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)
        return all.ifEmpty { listOf(fallbackDefault) }
    }
}
