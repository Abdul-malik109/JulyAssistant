package com.july.assistant

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * The cloud "brain" layer, driven by one universal BYOK slot.
 *
 * Three wire formats are supported behind the same interface: OpenAI-compatible
 * (`/chat/completions`), Anthropic (`/v1/messages`) and Google Gemini
 * (`:generateContent`). The rest of the app only sees a [BrainReply]; it never
 * talks to a vendor directly. When no cloud provider is configured, July says so
 * clearly and still runs its local command grammar; there is no bundled offline
 * language model.
 *
 * Privacy: only the recognised command text and a short conversation history are
 * sent. Profile values, contacts, screen text and audio never leave the phone
 * through this layer.
 */
data class BrainTurn(val role: String, val content: String)

data class BrainReply(
    val type: String,
    val text: String,
    val calls: List<Pair<String, JSONObject>>,
    val confidence: Double,
    val provider: String,
    val model: String = ""
)

enum class BrainFailure {
    NO_KEY, RATE_LIMIT, AUTH, NETWORK, SERVER, MODEL_RETIRED, BAD_RESPONSE
}

sealed class BrainResult {
    data class Ok(val reply: BrainReply) : BrainResult()
    data class Fail(val kind: BrainFailure, val detail: String) : BrainResult()
}

/** Live information for the settings screen. */
object BrainState {
    val lastProvider = MutableStateFlow("")
    val lastModelId = MutableStateFlow("")
    val lastError = MutableStateFlow("")
    val lastChain = MutableStateFlow<List<String>>(emptyList())
    val lastFailure = MutableStateFlow("")

    /**
     * One short line about the last completed action, kept for 60 seconds even
     * after the rolling chat history is cleared, so "turn it off" works.
     */
    val lastActionHint = MutableStateFlow("")
}

object Brain {

    private const val TAG = "JulyBrain"
    private const val DEFAULT_BRAIN_MODEL = "openai/gpt-oss-120b"

    /** Short rolling memory so "him", "that" and follow-up answers make sense. */
    private val history = ArrayDeque<BrainTurn>()
    private const val MAX_HISTORY = 8

    @Volatile private var providerModels: List<String> = emptyList()
    @Volatile private var providerModelsAt: Long = 0L
    private const val DISCOVERY_TTL_MS = 10 * 60 * 1000L

    // ------------------------------------------------------------------ config

    fun reset() {
        history.clear()
        BrainState.lastProvider.value = ""
        BrainState.lastModelId.value = ""
        BrainState.lastError.value = ""
        BrainState.lastChain.value = emptyList()
        BrainState.lastFailure.value = ""
        BrainState.lastActionHint.value = ""
    }

    fun clearHistory() = history.clear()

    fun rememberAssistant(text: String) {
        if (text.isBlank()) return
        history.addLast(BrainTurn("assistant", text.take(400)))
        while (history.size > MAX_HISTORY) history.removeFirst()
    }

    /** Honest, one-line description of the brain currently in use. */
    fun activeLine(): String {
        val provider = BrainState.lastProvider.value
        val model = BrainState.lastModelId.value
        return when {
            provider.isBlank() -> "Cloud Brain not configured"
            model.isBlank() || model.equals(provider, ignoreCase = true) -> provider
            else -> "$provider ($model)"
        }
    }

    /** The Brain slot key: the new slot first, then any legacy key. */
    fun brainKey(): String {
        ApiKeys.get("brain").takeIf { it.isNotEmpty() }?.let { return it }
        val legacyGemini = ApiKeys.get("gemini")
        val legacyGroq = ApiKeys.get("groq").ifEmpty { BuildConfig.GROQ_API_KEY }
        return when {
            legacyGroq.isNotEmpty() -> legacyGroq
            legacyGemini.isNotEmpty() -> legacyGemini
            else -> ""
        }
    }

    fun format(): ApiFormat {
        val key = brainKey()
        return ApiFormat.parse(AppSettings.state.value.brainFormat)
            ?: ApiFormat.detect(key)
    }

    fun baseUrl(key: String = brainKey()): String {
        val configured = AppSettings.state.value.brainBaseUrl
        return if (configured.isNotBlank()) {
            Byok.normalizeBaseUrl(configured)
        } else {
            Byok.normalizeBaseUrl(ApiFormat.defaultBase(key))
        }
    }

    fun brainModels(): List<String> {
        val s = AppSettings.state.value
        return Byok.parseModelChain(s.brainModel, s.brainFallbackModels, DEFAULT_BRAIN_MODEL)
    }

    /** STT key: the Brain key only when it belongs to an OpenAI-compatible host. */
    fun sttKey(): String {
        val s = AppSettings.state.value
        if (s.sttUseBrainKey && format() == ApiFormat.OPENAI) {
            val brain = brainKey()
            if (brain.isNotEmpty()) return brain
        }
        ApiKeys.get("stt").takeIf { it.isNotEmpty() }?.let { return it }
        return ApiKeys.get("groq").ifEmpty { BuildConfig.GROQ_API_KEY }
    }

    fun sttBaseUrl(): String {
        val s = AppSettings.state.value
        if (s.sttBaseUrl.isNotBlank()) return Byok.normalizeBaseUrl(s.sttBaseUrl)
        if (s.sttUseBrainKey) {
            val format = format()
            val base = baseUrl()
            // Anthropic/Gemini do not host Whisper; fall back to Groq's free one.
            if (format == ApiFormat.OPENAI) return base
        }
        return Byok.normalizeBaseUrl("https://api.groq.com/openai/v1")
    }

    fun ttsKey(): String {
        ApiKeys.get("tts").takeIf { it.isNotEmpty() }?.let { return it }
        // Only reuse the Brain key when the Brain itself points at OpenAI's own
        // host and the TTS slot has not named a different endpoint.
        val s = AppSettings.state.value
        if (s.sttUseBrainKey && s.ttsBaseUrl.isBlank()) {
            val key = brainKey()
            if (key.isNotEmpty() &&
                baseUrl(key).contains("api.openai.com", ignoreCase = true)
            ) {
                return key
            }
        }
        return ""
    }

    fun ttsBaseUrl(): String {
        val configured = AppSettings.state.value.ttsBaseUrl
        return if (configured.isNotBlank()) Byok.normalizeBaseUrl(configured)
        else Byok.normalizeBaseUrl("https://api.openai.com/v1")
    }

    /** Key lookup kept for VisionHelper, Gemini Live and older call sites. */
    fun keyFor(id: String): String = when (id) {
        "brain" -> brainKey()
        "stt" -> sttKey()
        "tts" -> ttsKey()
        "groq" -> {
            val legacy = ApiKeys.get("groq").ifEmpty { BuildConfig.GROQ_API_KEY }
            if (legacy.isNotEmpty()) legacy
            else if (format() == ApiFormat.OPENAI) brainKey() else ""
        }
        "gemini" -> {
            val legacy = ApiKeys.get("gemini")
            if (legacy.isNotEmpty()) legacy
            else if (format() == ApiFormat.GEMINI) brainKey() else ""
        }
        else -> ApiKeys.get(id)
    }

    fun available(): List<String> = if (brainKey().isEmpty()) emptyList() else listOf("brain")

    fun hasProvider(): Boolean = brainKey().isNotEmpty()

    fun providerOrder(): List<String> = available()

    fun modelFor(id: String): String = when (id) {
        "brain", "groq" -> brainModels().firstOrNull() ?: DEFAULT_BRAIN_MODEL
        "gemini" -> brainModels().firstOrNull()
            ?: DEFAULT_GEMINI_MODELS.firstOrNull() ?: DEFAULT_GEMINI
        else -> ""
    }

    fun labelFor(id: String): String = when (id) {
        "brain", "groq", "gemini" -> {
            val key = brainKey()
            "Brain Â· ${format().label} Â· ${hostOf(baseUrl(key))}"
        }
        else -> id
    }

    fun liveModel(): String =
        AppSettings.state.value.geminiLiveModel.ifBlank { DEFAULT_GEMINI_LIVE }

    fun liveThinking(): Boolean = AppSettings.state.value.geminiExtendedThinking

    // Legacy helpers retained for VisionHelper and older screens.
    fun geminiModels(): List<String> =
        Byok.parseModelChain(
            AppSettings.state.value.geminiModels,
            "",
            DEFAULT_GEMINI_MODELS.firstOrNull() ?: DEFAULT_GEMINI
        )

    fun groqModels(): List<String> = brainModels()

    /** Legacy parsers kept for older settings/callers and unit tests. */
    fun parseOpenRouterModels(raw: String): List<String> =
        raw.split('\n', ',', ';')
            .map { it.trim() }
            .filter { it.endsWith(":free", ignoreCase = true) }
            .distinct()
            .take(8)

    fun parseGeminiModels(raw: String): List<String> =
        raw.split('\n', ',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)

    fun knownModels(id: String): List<String> = when (id) {
        "brain", "groq", "gemini" -> (brainModels() + providerModels).distinct()
        else -> listOf(modelFor(id)).filter { it.isNotBlank() }
    }

    // ------------------------------------------------------------------ discovery

    fun refreshModels(id: String): List<String> {
        val key = brainKey()
        if (key.isEmpty()) return knownModels(id)
        fetchModels(key)?.let {
            if (it.isNotEmpty()) {
                providerModels = it
                providerModelsAt = System.currentTimeMillis()
            }
        }
        return knownModels(id)
    }

    fun forgetDiscovery() {
        providerModels = emptyList()
        providerModelsAt = 0L
    }

    private fun discovered(key: String, force: Boolean): List<String> {
        val now = System.currentTimeMillis()
        if (force || providerModels.isEmpty() || now - providerModelsAt > DISCOVERY_TTL_MS) {
            fetchModels(key)?.let {
                if (it.isNotEmpty()) {
                    providerModels = it
                    providerModelsAt = now
                }
            }
        }
        return providerModels
    }

    /** Lists chat-capable models for the active format (best-effort). */
    private fun fetchModels(key: String): List<String>? {
        val format = format()
        val base = baseUrl(key)
        return when (format) {
            ApiFormat.OPENAI -> withConnection(base + "/models", key) { root ->
                val data = root.optJSONArray("data") ?: return@withConnection emptyList<String>()
                val ids = mutableListOf<String>()
                for (i in 0 until data.length()) {
                    val id = data.optJSONObject(i)?.optString("id").orEmpty()
                    if (id.isBlank()) continue
                    val lower = id.lowercase(Locale.US)
                    if (NON_CHAT_MODEL_PARTS.any { lower.contains(it) }) continue
                    ids += id
                }
                preferredFirst(ids)
            }
            ApiFormat.ANTHROPIC -> withConnection(
                base + "/models",
                key,
                extra = mapOf("anthropic-version" to ANTHROPIC_VERSION)
            ) { root ->
                val data = root.optJSONArray("data") ?: return@withConnection emptyList<String>()
                val ids = mutableListOf<String>()
                for (i in 0 until data.length()) {
                    val id = data.optJSONObject(i)?.optString("id").orEmpty()
                    if (id.isNotBlank()) ids += id
                }
                preferredFirst(ids)
            }
            ApiFormat.GEMINI -> withConnection(base + "/models?key=$key", null) { root ->
                val data = root.optJSONArray("models") ?: return@withConnection emptyList<String>()
                val ids = mutableListOf<String>()
                for (i in 0 until data.length()) {
                    val model = data.optJSONObject(i) ?: continue
                    val id = model.optString("name").removePrefix("models/")
                    if (id.isBlank()) continue
                    val lower = id.lowercase(Locale.US)
                    if (NON_CHAT_MODEL_PARTS.any { lower.contains(it) }) continue
                    val methods = model.optJSONArray("supportedGenerationMethods")
                    var chat = methods == null
                    if (methods != null) {
                        for (m in 0 until methods.length()) {
                            if (methods.optString(m) == "generateContent") {
                                chat = true
                                break
                            }
                        }
                    }
                    if (chat) ids += id
                }
                preferredFirst(ids)
            }
        }
    }

    private fun preferredFirst(ids: List<String>): List<String> {
        val preferred = brainModels().filter { it in ids }
        return preferred + ids.filter { it !in preferred }
    }

    private fun <T> withConnection(
        url: String,
        bearer: String?,
        extra: Map<String, String> = emptyMap(),
        parse: (JSONObject) -> T
    ): T? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 6_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Content-Type", "application/json")
            if (bearer != null) {
                if (format() == ApiFormat.ANTHROPIC) {
                    conn.setRequestProperty("x-api-key", bearer)
                } else {
                    conn.setRequestProperty("Authorization", "Bearer $bearer")
                }
            }
            extra.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (conn.responseCode != 200) {
                Log.w(TAG, "GET $url HTTP ${conn.responseCode}")
                null
            } else {
                parse(JSONObject(conn.inputStream.bufferedReader().readText()))
            }
        } catch (e: Exception) {
            Log.w(TAG, "GET $url failed", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------------ probe

    /** One-off health check used by Settings. Includes provider and latency. */
    fun probe(id: String): String {
        val providerId = if (id == "brain" || id == "groq" || id == "gemini") "brain" else id
        val key = if (providerId == "brain") brainKey() else keyFor(id)
        if (key.isEmpty()) return "No key saved"
        val format = format()
        val base = baseUrl(key)
        val chain = brainModels().toMutableList()
        var last = "No connection"
        var healed = false
        var index = 0
        val started = System.currentTimeMillis()
        while (index < chain.size && index < 10) {
            val model = chain[index++]
            val answer = runCatching {
                probeOnce(format, base, key, model)
            }.getOrElse { e -> "No connection Â· ${e.message ?: "network error"}" }
            if (answer.startsWith("HTTP 200") || answer.startsWith("Connected")) {
                val ms = System.currentTimeMillis() - started
                return "Connected Â· ${format.label} Â· $model Â· ${ms}ms"
            }
            last = answer
            if ((answer.startsWith("HTTP 404") || answer.contains("not found", true)) && !healed) {
                healed = true
                chain.addAll(discovered(key, force = true).filter { it !in chain }.take(4))
                continue
            }
            if (answer.startsWith("HTTP 401") || answer.startsWith("HTTP 403") ||
                answer.startsWith("HTTP 429") || answer.startsWith("No connection")
            ) break
        }
        return last
    }

    private fun probeOnce(
        format: ApiFormat,
        base: String,
        key: String,
        model: String
    ): String {
        val (url, body) = requestOf(
            format, base, model, "Reply with the single word OK.", null, 64, JSONArray(), false
        )
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            applyAuth(conn, format, key)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = runCatching { stream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
            when (code) {
                200 -> {
                    val arrayName = if (format == ApiFormat.GEMINI) "candidates" else "choices"
                    val arr = runCatching { JSONObject(raw).optJSONArray(arrayName) }.getOrNull()
                    if (format == ApiFormat.ANTHROPIC) {
                        val content = runCatching { JSONObject(raw).optJSONArray("content") }.getOrNull()
                        if (content != null && content.length() > 0) "HTTP 200 Â· $model"
                        else "HTTP 200 Â· reply had no content"
                    } else if (arr != null && arr.length() > 0) {
                        "HTTP 200 Â· $model"
                    } else {
                        "HTTP 200 Â· reply had no $arrayName"
                    }
                }
                401, 403 -> "HTTP $code Â· Invalid Key Â· ${failureDetail(code, raw)}"
                404 -> "HTTP 404 Â· Model Retired Â· ${failureDetail(code, raw)}"
                429 -> "HTTP 429 Â· Quota Exceeded Â· ${failureDetail(code, raw)}"
                else -> "HTTP $code Â· ${failureDetail(code, raw)}"
            }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    // ------------------------------------------------------------------ complete

    /**
     * One-shot completion with a bespoke system prompt, no tools and no chat
     * history. Used for the formal email polisher so the assistant prompt and
     * the user's recent commands cannot leak into the draft.
     */
    fun completePlain(system: String, userText: String, maxTokens: Int = 700): String? {
        val key = brainKey()
        if (key.isEmpty()) return null
        val format = format()
        val base = baseUrl(key)
        var index = 0
        val chain = brainModels()
        while (index < chain.size && index < 4) {
            val model = chain[index++]
            when (val result = callOnce(
                format, base, key, model, system, userText, JSONArray(), true,
                includeHistory = false, maxTokens = maxTokens
            )) {
                is BrainResult.Ok -> {
                    val text = result.reply.text.trim()
                    if (text.isNotEmpty()) return text
                }
                is BrainResult.Fail -> {
                    if (result.kind == BrainFailure.AUTH ||
                        result.kind == BrainFailure.NO_KEY ||
                        result.kind == BrainFailure.NETWORK
                    ) return null
                }
            }
        }
        return null
    }

    fun complete(userText: String): BrainReply? {
        val key = brainKey()
        if (key.isEmpty()) {
            BrainState.lastFailure.value = "No cloud key saved"
            return null
        }
        val format = format()
        val base = baseUrl(key)
        val system = BrainPrompts.system(System.currentTimeMillis())
        val tools = ToolRegistry.groqJsonFor(userText)
        val chain = brainModels().toMutableList()
        var last: BrainResult = BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no model")
        var healed = false
        var index = 0
        val started = System.currentTimeMillis()
        while (index < chain.size && index < 10) {
            val model = chain[index++]
            var result = callOnce(
                format, base, key, model, system, userText, tools, true
            )
            // A brand-new model may reject native tools. Retry once with plain
            // structured-JSON instructions so any model still works.
            if (result is BrainResult.Fail && result.kind == BrainFailure.BAD_RESPONSE &&
                looksLikeToolsRejection(result.detail)
            ) {
                result = callOnce(
                    format, base, key, model, system, userText, tools, false
                )
            }
            when (result) {
                is BrainResult.Ok -> {
                    history.addLast(BrainTurn("user", userText.take(400)))
                    history.addLast(BrainTurn("assistant", summarise(result.reply)))
                    while (history.size > MAX_HISTORY) history.removeFirst()
                    BrainState.lastProvider.value = result.reply.provider
                    BrainState.lastModelId.value = result.reply.model
                    BrainState.lastError.value = ""
                    BrainState.lastFailure.value = ""
                    BrainState.lastChain.value = chain
                    Log.d(TAG, "answered by ${result.reply.provider} ${result.reply.model} " +
                        "in ${System.currentTimeMillis() - started}ms")
                    return result.reply
                }
                is BrainResult.Fail -> {
                    last = result
                    BrainState.lastError.value =
                        "${format.label}: ${friendly(result.kind)} Â· ${result.detail.take(120)}"
                    BrainState.lastFailure.value = result.kind.name
                    if (result.kind == BrainFailure.AUTH ||
                        result.kind == BrainFailure.NO_KEY ||
                        result.kind == BrainFailure.NETWORK
                    ) break
                    if (result.kind == BrainFailure.MODEL_RETIRED && !healed) {
                        healed = true
                        chain.addAll(
                            discovered(key, force = true).filter { it !in chain }.take(4)
                        )
                    }
                }
            }
        }
        return null
    }

    private fun friendly(kind: BrainFailure): String = when (kind) {
        BrainFailure.NO_KEY -> "no key"
        BrainFailure.RATE_LIMIT -> "free limit reached"
        BrainFailure.AUTH -> "key rejected"
        BrainFailure.NETWORK -> "no connection"
        BrainFailure.SERVER -> "provider error"
        BrainFailure.MODEL_RETIRED -> "model retired"
        BrainFailure.BAD_RESPONSE -> "unexpected reply"
    }

    private fun summarise(reply: BrainReply): String = when {
        reply.calls.isNotEmpty() -> "Tools: " + reply.calls.joinToString { it.first }
        reply.text.isNotBlank() -> reply.text.take(300)
        else -> "(no action)"
    }

    // ------------------------------------------------------------------ adapters

    private fun callOnce(
        format: ApiFormat,
        base: String,
        key: String,
        model: String,
        system: String,
        userText: String,
        tools: JSONArray,
        sendTools: Boolean,
        includeHistory: Boolean = true,
        maxTokens: Int = 500
    ): BrainResult {
        val (url, body) = requestOf(
            format, base, model, system, userText, maxTokens, tools, sendTools, includeHistory
        )
        val label = format.label
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Content-Type", "application/json")
            applyAuth(conn, format, key)
            if (base.contains("openrouter.ai", ignoreCase = true)) {
                conn.setRequestProperty("HTTP-Referer", "https://july.assistant")
                conn.setRequestProperty("X-Title", "July Assistant")
            }
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != 200) {
                val text = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                Log.w(TAG, "$label HTTP $code: ${text?.take(200)}")
                return BrainResult.Fail(httpFailure(code, text), failureDetail(code, text))
            }
            val root = JSONObject(conn.inputStream.bufferedReader().readText())
            when (format) {
                ApiFormat.OPENAI -> parseOpenAi(root, label, model)
                ApiFormat.ANTHROPIC -> parseAnthropic(root, label, model)
                ApiFormat.GEMINI -> parseGemini(root, label, model)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$label request failed", e)
            BrainResult.Fail(BrainFailure.NETWORK, e.message ?: "network error")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Builds the URL and JSON body for one format. Pure enough to unit test. */
    private fun requestOf(
        format: ApiFormat,
        base: String,
        model: String,
        system: String,
        userText: String?,
        maxTokens: Int,
        tools: JSONArray,
        sendTools: Boolean,
        includeHistory: Boolean = true
    ): Pair<String, JSONObject> {
        val historyTurns = if (includeHistory) history.toList() else emptyList()
        val prompt = if (sendTools) system else system + STRUCTURED_INSTRUCTIONS
        return when (format) {
            ApiFormat.OPENAI -> {
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", prompt))
                if (userText != null) {
                    for (turn in historyTurns) {
                        messages.put(JSONObject().put("role", turn.role).put("content", turn.content))
                    }
                    messages.put(JSONObject().put("role", "user").put("content", userText.take(4000)))
                } else {
                    messages.put(JSONObject().put("role", "user").put("content", "Reply with OK."))
                }
                val body = JSONObject()
                    .put("model", model)
                    .put("messages", messages)
                    .put("temperature", 0.2)
                    .put("max_tokens", maxTokens)
                if (sendTools && tools.length() > 0) {
                    body.put("tool_choice", "auto").put("tools", tools)
                }
                Byok.join(base, "chat/completions") to body
            }

            ApiFormat.ANTHROPIC -> {
                val messages = JSONArray()
                if (userText != null) {
                    for (turn in historyTurns) {
                        messages.put(
                            JSONObject()
                                .put("role", if (turn.role == "assistant") "assistant" else "user")
                                .put("content", turn.content)
                        )
                    }
                    messages.put(JSONObject().put("role", "user").put("content", userText.take(4000)))
                } else {
                    messages.put(JSONObject().put("role", "user").put("content", "Reply with OK."))
                }
                val body = JSONObject()
                    .put("model", model)
                    .put("max_tokens", maxTokens)
                    .put("temperature", 0.2)
                    .put("system", prompt)
                    .put("messages", messages)
                if (sendTools && tools.length() > 0) {
                    body.put("tools", anthropicTools(tools))
                }
                Byok.join(base, "messages") to body
            }

            ApiFormat.GEMINI -> {
                val contents = JSONArray()
                if (userText != null) {
                    for (turn in historyTurns) {
                        contents.put(
                            JSONObject()
                                .put("role", if (turn.role == "assistant") "model" else "user")
                                .put(
                                    "parts",
                                    JSONArray().put(JSONObject().put("text", turn.content))
                                )
                        )
                    }
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", userText.take(4000))))
                    )
                } else {
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK.")))
                    )
                }
                val body = JSONObject()
                    .put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    )
                    .put("contents", contents)
                    .put(
                        "generationConfig",
                        JSONObject().put("temperature", 0.2).put("maxOutputTokens", maxTokens)
                    )
                if (sendTools && tools.length() > 0) {
                    val declarations = JSONArray()
                    for (i in 0 until tools.length()) {
                        val fn = tools.getJSONObject(i).getJSONObject("function")
                        declarations.put(
                            JSONObject()
                                .put("name", fn.getString("name"))
                                .put("description", fn.getString("description"))
                                .put("parameters", fn.getJSONObject("parameters"))
                        )
                    }
                    body.put(
                        "tools",
                        JSONArray().put(JSONObject().put("functionDeclarations", declarations))
                    )
                }
                val encoded = URLEncoder.encode(model, "UTF-8")
                Byok.join(base, "models/$encoded:generateContent") to body
            }
        }
    }

    private fun anthropicTools(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val fn = tools.getJSONObject(i).getJSONObject("function")
            out.put(
                JSONObject()
                    .put("name", fn.getString("name"))
                    .put("description", fn.getString("description"))
                    .put("input_schema", fn.getJSONObject("parameters"))
            )
        }
        return out
    }

    private fun parseOpenAi(root: JSONObject, label: String, model: String): BrainResult {
        val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: return BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no message")
        val calls = mutableListOf<Pair<String, JSONObject>>()
        msg.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val fn = arr.optJSONObject(i)?.optJSONObject("function") ?: continue
                addCall(fn.optString("name"), fn.optString("arguments", "{}"), calls)
            }
        }
        if (calls.isNotEmpty()) {
            return BrainResult.Ok(BrainReply("call", "", calls, 0.92, label, model))
        }
        val content = msg.optString("content", "").trim()
            .ifEmpty { msg.optJSONArray("content")?.joinText().orEmpty() }
        if (content.isNotBlank()) {
            structured(content)?.let { return BrainResult.Ok(it.asReply(label, model)) }
            return BrainResult.Ok(BrainReply("answer", content.take(600), emptyList(), 0.82, label, model))
        }
        return BrainResult.Ok(BrainReply("call", "", emptyList(), 0.5, label, model))
    }

    private fun parseAnthropic(root: JSONObject, label: String, model: String): BrainResult {
        val content = root.optJSONArray("content")
            ?: return BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no content")
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val texts = mutableListOf<String>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "tool_use" -> addCall(
                    block.optString("name"),
                    block.optJSONObject("input")?.toString() ?: "{}",
                    calls
                )
                "text" -> block.optString("text").takeIf { it.isNotBlank() }?.let { texts += it }
            }
        }
        if (calls.isNotEmpty()) {
            return BrainResult.Ok(BrainReply("call", "", calls, 0.92, label, model))
        }
        val text = texts.joinToString(" ").trim()
        if (text.isNotBlank()) {
            structured(text)?.let { return BrainResult.Ok(it.asReply(label, model)) }
            return BrainResult.Ok(BrainReply("answer", text.take(600), emptyList(), 0.82, label, model))
        }
        return BrainResult.Ok(BrainReply("call", "", emptyList(), 0.5, label, model))
    }

    private fun parseGemini(root: JSONObject, label: String, model: String): BrainResult {
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no parts")
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val texts = mutableListOf<String>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            part.optJSONObject("functionCall")?.let { fn ->
                addCall(fn.optString("name"), (fn.optJSONObject("args") ?: JSONObject()).toString(), calls)
            }
            part.optString("text").takeIf { it.isNotBlank() }?.let { texts += it }
        }
        if (calls.isNotEmpty()) {
            return BrainResult.Ok(BrainReply("call", "", calls, 0.9, label, model))
        }
        val text = texts.joinToString(" ").trim()
        if (text.isNotBlank()) {
            structured(text)?.let { return BrainResult.Ok(it.asReply(label, model)) }
            return BrainResult.Ok(BrainReply("answer", text.take(600), emptyList(), 0.8, label, model))
        }
        return BrainResult.Ok(BrainReply("call", "", emptyList(), 0.5, label, model))
    }

    private fun addCall(name: String, argsRaw: String, out: MutableList<Pair<String, JSONObject>>) {
        if (!ToolRegistry.exists(name)) return
        val args = runCatching { JSONObject(argsRaw) }.getOrDefault(JSONObject())
        out += name to args
    }

    private fun JSONArray.joinText(): String {
        val parts = mutableListOf<String>()
        for (i in 0 until length()) {
            val o = optJSONObject(i) ?: continue
            val t = o.optString("text")
            if (t.isNotBlank()) parts += t
        }
        return parts.joinToString(" ")
    }

    private data class Structured(val text: String, val calls: List<Pair<String, JSONObject>>)

    private fun structured(raw: String): Structured? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull() ?: return null
        val calls = mutableListOf<Pair<String, JSONObject>>()
        json.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                addCall(o.optString("name"), (o.optJSONObject("arguments") ?: JSONObject()).toString(), calls)
            }
        }
        val text = json.optString("text").trim()
        if (calls.isEmpty() && text.isBlank()) return null
        return Structured(text, calls)
    }

    private fun Structured.asReply(label: String, model: String): BrainReply =
        if (calls.isNotEmpty()) {
            BrainReply("call", "", calls, 0.9, label, model)
        } else {
            BrainReply("answer", text.take(600), emptyList(), 0.8, label, model)
        }

    private fun applyAuth(conn: HttpURLConnection, format: ApiFormat, key: String) {
        when (format) {
            ApiFormat.ANTHROPIC -> {
                conn.setRequestProperty("x-api-key", key)
                conn.setRequestProperty("anthropic-version", ANTHROPIC_VERSION)
            }
            ApiFormat.GEMINI -> conn.setRequestProperty("x-goog-api-key", key)
            ApiFormat.OPENAI -> conn.setRequestProperty("Authorization", "Bearer $key")
        }
    }

    private fun hostOf(url: String): String = runCatching {
        URL(url).host.removePrefix("www.")
    }.getOrDefault(url).ifBlank { "custom endpoint" }

    private fun httpFailure(code: Int, raw: String?): BrainFailure {
        if (code == 404) return BrainFailure.MODEL_RETIRED
        if (code == 400) {
            val lower = raw.orEmpty().lowercase(Locale.US)
            if (MODEL_RETIRED_HINTS.any { lower.contains(it) }) {
                return BrainFailure.MODEL_RETIRED
            }
        }
        return when (code) {
            401, 403 -> BrainFailure.AUTH
            402, 429 -> BrainFailure.RATE_LIMIT
            in 500..599 -> BrainFailure.SERVER
            else -> BrainFailure.BAD_RESPONSE
        }
    }

    private fun looksLikeToolsRejection(detail: String): Boolean {
        val lower = detail.lowercase(Locale.US)
        return TOOLS_REJECTION_HINTS.any { lower.contains(it) }
    }

    /** Exact HTTP status plus the provider's own error message. */
    private fun failureDetail(code: Int, raw: String?): String {
        val message = runCatching {
            val root = JSONObject(raw.orEmpty())
            root.optJSONObject("error")?.optString("message")
                ?: root.optString("message")
                ?: root.optString("error")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return if (message == null) "HTTP $code" else "HTTP $code: ${message.take(200)}"
    }

    // ------------------------------------------------------------------ constants

    const val DEFAULT_OPENROUTER = "nvidia/nemotron-3-ultra-550b-a55b:free"
    val DEFAULT_OPENROUTER_MODELS = listOf(DEFAULT_OPENROUTER)

    const val DEFAULT_GEMINI = "gemini-3.8-flash"
    val DEFAULT_GEMINI_MODELS = listOf("gemini-3.8-flash", "gemini-3.5-flash-lite")

    const val DEFAULT_GEMINI_LIVE = "gemini-3.1-flash-live-preview"
    const val LIVE_WS_ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val DEFAULT_GROQ = "openai/gpt-oss-120b"
    val DEFAULT_GROQ_MODELS = listOf("openai/gpt-oss-120b")
    const val DEFAULT_CEREBRAS = "llama-3.3-70b"

    private const val ANTHROPIC_VERSION = "2023-06-01"

    private const val STRUCTURED_INSTRUCTIONS =

        "\n\nReturn ONLY compact JSON with this exact shape: " +
            "{\"text\":\"short spoken reply\",\"tool_calls\":[{\"name\":\"tool_name\",\"arguments\":{}}]}. " +
            "Use an empty tool_calls array when no action is needed. No markdown."

    private val NON_CHAT_MODEL_PARTS = listOf(
        "whisper", "tts", "text-to-speech", "embed", "embedding", "guard",
        "moderation", "rerank", "playai", "distil", "safety", "imagen",
        "veo", "aqa"
    )

    private val MODEL_RETIRED_HINTS = listOf(
        "model_not_found", "model not found", "not found", "does not exist",
        "unknown model", "invalid model", "decommissioned", "no longer supported",
        "not supported", "not available"
    )

    private val TOOLS_REJECTION_HINTS = listOf(
        "tool", "function", "schema", "tool_choice", "input_schema", "400",
        "bad request", "invalid argument", "unknown field"
    )
}
