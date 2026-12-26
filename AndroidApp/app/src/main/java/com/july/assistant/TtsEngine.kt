package com.july.assistant

/**
 * Clean zero-fallback TTS engine contract.
 * Callers route strictly through the user's chosen engine:
 *   - [TtsMode.OFFLINE_SHERPA]: in-process Sherpa-ONNX Piper VITS (fast, CPU)
 *   - [TtsMode.CLOUD_API]: pluggable HTTPS-only BYOK Cloud TTS API
 */
enum class TtsMode(val id: String, val label: String) {
    OFFLINE_SHERPA("sherpa", "Offline (Sherpa-ONNX Piper VITS)"),
    CLOUD_API("cloud_api", "Cloud TTS API (BYOK)");

    companion object {
        fun parse(raw: String?): TtsMode = when (raw?.trim()?.lowercase()) {
            "cloud_api", "openai", "api" -> CLOUD_API
            // "pocket" is a legacy saved value from the old offline default;
            // migrate it to the fast Sherpa-ONNX offline path.
            "sherpa", "piper", "offline", "local", "pocket", null, "" -> OFFLINE_SHERPA
            else -> OFFLINE_SHERPA
        }
    }
}

enum class SttMode(val id: String, val label: String) {
    MOONSHINE_OFFLINE("moonshine", "Offline (Moonshine English)"),
    GROQ_CLOUD("groq", "Cloud (Groq Whisper / multilingual)");

    companion object {
        fun parse(raw: String?): SttMode = when (raw?.trim()?.lowercase()) {
            "moonshine", "offline", "local" -> MOONSHINE_OFFLINE
            else -> GROQ_CLOUD
        }
    }
}

enum class CloudTtsPreset(
    val id: String,
    val label: String,
    val defaultEndpoint: String,
    val defaultAuthHeader: String,
    val defaultFormat: String
) {
    OPENAI_COMPATIBLE(
        id = "openai_compatible",
        label = "OpenAI-Compatible",
        defaultEndpoint = "",
        defaultAuthHeader = "Authorization",
        defaultFormat = "mp3"
    ),
    GROQ_ORPHEUS(
        id = "groq_orpheus",
        label = "Groq Orpheus",
        defaultEndpoint = "https://api.groq.com/openai/v1/audio/speech",
        defaultAuthHeader = "Authorization",
        defaultFormat = "wav"
    ),
    ELEVENLABS(
        id = "elevenlabs",
        label = "ElevenLabs",
        defaultEndpoint = "https://api.elevenlabs.io/v1/text-to-speech/{voice_id}",
        defaultAuthHeader = "xi-api-key",
        defaultFormat = "mp3"
    ),
    CUSTOM(
        id = "custom",
        label = "Custom HTTPS",
        defaultEndpoint = "",
        defaultAuthHeader = "Authorization",
        defaultFormat = "wav"
    );

    companion object {
        fun parse(raw: String?): CloudTtsPreset =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
                ?: OPENAI_COMPATIBLE
    }
}

interface TtsEngine {
    fun isReady(): Boolean
    fun statusMessage(): String
    fun speak(
        text: String,
        onStart: () -> Unit = {},
        onDone: () -> Unit = {},
        onError: (String) -> Unit = {}
    ): Boolean
    fun stop()
}

/**
 * Script-safe sentence chunker for English, Tamil, and Tamil–English
 * code-mixed replies. Splits strictly on `.`, `?`, `!`, and newlines so Indic
 * words are never swallowed or corrupted by an English-only tokenizer.
 */
object TextSplitter {

    private val SPLIT_BOUNDARY = Regex("""(?<=[.!?।])\s+|\r?\n+""")

    fun splitSentences(raw: String, maxChunkChars: Int = 220): List<String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val limit = maxChunkChars.coerceAtLeast(40)
        val out = mutableListOf<String>()
        for (part in text.split(SPLIT_BOUNDARY)) {
            val clean = part.trim()
            if (clean.isEmpty()) continue
            if (clean.length <= limit) {
                out.add(clean)
            } else {
                var remaining = clean
                while (remaining.length > limit) {
                    val cut = remaining.lastIndexOf(' ', limit)
                        .takeIf { it > limit / 3 }
                        ?: limit
                    out.add(remaining.substring(0, cut).trim())
                    remaining = remaining.substring(cut).trim()
                }
                if (remaining.isNotEmpty()) out.add(remaining)
            }
        }
        return out
    }
}
