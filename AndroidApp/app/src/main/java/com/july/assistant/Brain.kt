package com.july.assistant

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * The cloud "brain" layer.
 *
 * One interface, several free providers, automatic fallback. July asks providers
 * in the order the user chose (or a sensible default), and silently moves to the
 * next one on a rate limit, auth error or network failure. The rest of the app
 * only sees a [BrainReply]; it never talks to a vendor directly.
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
    val provider: String
)

enum class BrainFailure { NO_KEY, RATE_LIMIT, AUTH, NETWORK, SERVER, BAD_RESPONSE }

sealed class BrainResult {
    data class Ok(val reply: BrainReply) : BrainResult()
    data class Fail(val kind: BrainFailure, val detail: String) : BrainResult()
}

/** Live information for the settings screen. */
object BrainState {
    val lastProvider = MutableStateFlow("")
    val lastError = MutableStateFlow("")
    val lastChain = MutableStateFlow<List<String>>(emptyList())
    val lastFailure = MutableStateFlow("")
}

object Brain {

    private const val TAG = "JulyBrain"

    /** Order used for "Auto": Groq first, then Gemini, then the on-device model. */
    private val DEFAULT_ORDER = listOf("groq", "gemini")

    private val providers: Map<String, Provider> = mapOf(
        "openrouter" to Provider(
            id = "openrouter",
            label = "OpenRouter",
            endpoint = "https://openrouter.ai/api/v1/chat/completions",
            extraHeaders = mapOf(
                "HTTP-Referer" to "https://july.assistant",
                "X-Title" to "July Assistant"
            )
        ),
        "gemini" to Provider(
            id = "gemini",
            label = "Gemini",
            endpoint = "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent",
            gemini = true
        ),
        "groq" to Provider(
            id = "groq",
            label = "Groq",
            endpoint = "https://api.groq.com/openai/v1/chat/completions"
        ),
        "cerebras" to Provider(
            id = "cerebras",
            label = "Cerebras",
            endpoint = "https://api.cerebras.ai/v1/chat/completions"
        )
    )

    private class Provider(
        val id: String,
        val label: String,
        val endpoint: String,
        val gemini: Boolean = false,
        val extraHeaders: Map<String, String> = emptyMap()
    )

    /** Short rolling memory so "him", "that" and follow-up answers make sense. */
    private val history = ArrayDeque<BrainTurn>()
    private const val MAX_HISTORY = 8

    fun reset() {
        history.clear()
        BrainState.lastProvider.value = ""
        BrainState.lastError.value = ""
        BrainState.lastChain.value = emptyList()
        BrainState.lastFailure.value = ""
    }

    /**
     * Drops the rolling conversation memory after a completed task. Call this
     * from the service once an action, answer or confirmation is finished; only
     * an active ask_user clarification / "then" chain keeps context.
     */
    fun clearHistory() {
        history.clear()
    }

    fun rememberAssistant(text: String) {
        if (text.isBlank()) return
        history.addLast(BrainTurn("assistant", text.take(400)))
        while (history.size > MAX_HISTORY) history.removeFirst()
    }

    fun hasProvider(): Boolean = available().isNotEmpty()

    /** Stored key first, then the Groq development key compiled into the APK. */
    private fun keyFor(id: String): String {
        val stored = ApiKeys.get(id)
        if (stored.isNotEmpty()) return stored
        return if (id == "groq") BuildConfig.GROQ_API_KEY else ""
    }

    fun available(): List<String> = DEFAULT_ORDER.filter { keyFor(it).isNotEmpty() }

    fun modelFor(id: String): String {
        val s = AppSettings.state.value
        return when (id) {
            "openrouter" -> openRouterModels().firstOrNull() ?: DEFAULT_OPENROUTER
            "gemini" -> geminiModels().firstOrNull() ?: DEFAULT_GEMINI
            "groq" -> groqModels().firstOrNull() ?: DEFAULT_GROQ
            "cerebras" -> s.cerebrasModel.ifBlank { DEFAULT_CEREBRAS }
            else -> ""
        }
    }

    /**
     * Groq's fallback chain. The first model is the main brain; the second is
     * used when the first is rate-limited or retired.
     */
    fun groqModels(): List<String> {
        val parsed = parseGroqModels(AppSettings.state.value.groqModels)
        return parsed.ifEmpty { DEFAULT_GROQ_MODELS }
    }

    fun parseGroqModels(raw: String): List<String> = raw
        .split('\n', ',', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(3)

    /**
     * The OpenRouter fallback chain: only `:free` variants are ever used, so a
     * paid model accidentally pasted into Settings can never spend money.
     */
    fun openRouterModels(): List<String> {
        val parsed = parseOpenRouterModels(AppSettings.state.value.openRouterModels)
        return parsed.ifEmpty { DEFAULT_OPENROUTER_MODELS }
    }

    /** Pure parser for the Settings text: paid ids are always discarded. */
    fun parseOpenRouterModels(raw: String): List<String> = raw
        .split('\n', ',', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.endsWith(":free") }
        .distinct()
        .take(8)

    /**
     * Gemini's fallback chain. Unlike OpenRouter there is no `:free` suffix;
     * the AI Studio free tier is selected by keeping billing disabled there.
     */
    fun geminiModels(): List<String> {
        val parsed = parseGeminiModels(AppSettings.state.value.geminiModels)
        return parsed.ifEmpty { DEFAULT_GEMINI_MODELS }
    }

    fun parseGeminiModels(raw: String): List<String> = raw
        .split('\n', ',', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(6)

    /** Current free, tool-capable OpenRouter models, strongest-known first. */
    fun fetchFreeModels(): List<String> = withConnection(MODELS_ENDPOINT, null) { root ->
        val data = root.optJSONArray("data") ?: return@withConnection emptyList()
        val found = mutableListOf<String>()
        for (i in 0 until data.length()) {
            val model = data.optJSONObject(i) ?: continue
            val id = model.optString("id")
            if (!id.endsWith(":free")) continue
            val params = model.optJSONArray("supported_parameters") ?: continue
            var tools = false
            for (p in 0 until params.length()) {
                if (params.optString(p) == "tools") { tools = true; break }
            }
            if (tools) found += id
        }
        val preferred = DEFAULT_OPENROUTER_MODELS.filter { it in found }
        preferred + found.filter { it !in preferred }
    } ?: emptyList()

    data class FreeQuota(val used: Int, val limit: Int, val remaining: Int)

    /** Reads the account's free-model daily counter (no request is spent). */
    fun freeQuota(): FreeQuota? {
        val key = keyFor("openrouter")
        if (key.isEmpty()) return null
        return withConnection(KEY_ENDPOINT, key) { root ->
            val info = root.optJSONObject("data")?.optJSONObject("free_model_daily_requests")
                ?: return@withConnection null
            FreeQuota(
                used = info.optInt("used"),
                limit = info.optInt("limit"),
                remaining = info.optInt("remaining")
            )
        }
    }

    private fun <T> withConnection(
        url: String,
        bearer: String?,
        parse: (JSONObject) -> T
    ): T? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 6_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Content-Type", "application/json")
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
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

    fun labelFor(id: String): String = providers[id]?.label ?: id

    /** One-off connectivity check used by the Settings screen. */
    fun probe(id: String): String {
        if (!ApiKeys.has(id) && keyFor(id).isEmpty()) return "No key saved"
        val result = runCatching {
            call(id, "You are a connection test. Reply with the single word OK.", "ping", includeHistory = false)
        }.getOrNull() ?: return "Failed"
        return when (result) {
            is BrainResult.Ok -> "Connected · ${modelFor(id)}"
            is BrainResult.Fail -> when (result.kind) {
                BrainFailure.NO_KEY -> "No key saved"
                BrainFailure.RATE_LIMIT -> "Free limit reached"
                BrainFailure.AUTH -> "Key rejected"
                BrainFailure.NETWORK -> "No connection"
                BrainFailure.SERVER -> "Provider error"
                BrainFailure.BAD_RESPONSE -> "Unexpected reply"
            }
        }
    }

    fun providerOrder(): List<String> {
        val preferred = AppSettings.state.value.brainProvider
        val withKeys = available()
        if (withKeys.isEmpty()) return emptyList()
        val ordered = if (preferred == "auto" || preferred !in withKeys) {
            withKeys
        } else {
            listOf(preferred) + withKeys.filter { it != preferred }
        }
        return ordered
    }

    /**
     * Sends one turn and returns the model's decision, or null when every
     * provider failed or none is configured (the caller falls back on-device).
     */
    fun complete(userText: String): BrainReply? {
        val order = providerOrder()
        if (order.isEmpty()) {
            BrainState.lastFailure.value = "No cloud key saved"
            return null
        }
        val system = BrainPrompts.system(System.currentTimeMillis())
        // Only the tools relevant to this command (plus ask_user) are sent. This
        // keeps prompts small on a 4 GB phone and makes tool choice more reliable.
        val tools = ToolRegistry.groqJsonFor(userText)
        val attempts = mutableListOf<String>()
        for (id in order) {
            attempts += labelFor(id)
            BrainState.lastChain.value = attempts.toList()
            val result = runCatching { call(id, system, userText, true, tools) }
                .getOrElse { e ->
                    Log.w(TAG, "$id threw", e)
                    BrainResult.Fail(BrainFailure.NETWORK, e.message ?: "network error")
                }
            when (result) {
                is BrainResult.Ok -> {
                    history.addLast(BrainTurn("user", userText.take(400)))
                    history.addLast(BrainTurn("assistant", summarise(result.reply)))
                    while (history.size > MAX_HISTORY) history.removeFirst()
                    BrainState.lastProvider.value = labelFor(id)
                    BrainState.lastError.value = ""
                    BrainState.lastFailure.value = ""
                    return result.reply
                }
                is BrainResult.Fail -> {
                    Log.w(TAG, "$id failed: ${result.kind} ${result.detail.take(160)}")
                    BrainState.lastError.value = "${labelFor(id)}: ${friendly(result.kind)}"
                    BrainState.lastFailure.value = result.kind.name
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
        BrainFailure.BAD_RESPONSE -> "unexpected reply"
    }

    private fun summarise(reply: BrainReply): String = when {
        reply.calls.isNotEmpty() -> "Tools: " + reply.calls.joinToString { it.first }
        reply.text.isNotBlank() -> reply.text.take(300)
        else -> "(no action)"
    }

    // ------------------------------------------------------------------ dispatch

    private fun call(
        id: String,
        system: String,
        userText: String,
        includeHistory: Boolean = true,
        tools: JSONArray = ToolRegistry.groqJson()
    ): BrainResult {
        val provider = providers[id] ?: return BrainResult.Fail(BrainFailure.NO_KEY, "unknown")
        val key = keyFor(id)
        if (key.isEmpty()) return BrainResult.Fail(BrainFailure.NO_KEY, "missing key")
        val model = modelFor(id)
        return if (provider.gemini) {
            geminiChain(provider, key, system, userText, includeHistory, tools)
        } else {
            openAiChain(provider, key, model, system, userText, includeHistory, tools)
        }
    }

    /** Tries each configured model before giving up on the provider. */
    private fun openAiChain(
        provider: Provider,
        key: String,
        model: String,
        system: String,
        userText: String,
        includeHistory: Boolean,
        tools: JSONArray
    ): BrainResult {
        val chain = when (provider.id) {
            "groq" -> groqModels()
            "openrouter" -> openRouterModels()
            else -> listOf(model)
        }
        var last: BrainResult = BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no model")
        for (next in chain) {
            when (val result = openAiOnce(provider, key, next, system, userText, includeHistory, tools)) {
                is BrainResult.Ok -> return result
                is BrainResult.Fail -> {
                    last = result
                    if (result.kind == BrainFailure.AUTH ||
                        result.kind == BrainFailure.NO_KEY ||
                        result.kind == BrainFailure.NETWORK
                    ) break
                }
            }
        }
        return last
    }

    /** Tries each configured Gemini model before giving up on the provider. */
    private fun geminiChain(
        provider: Provider,
        key: String,
        system: String,
        userText: String,
        includeHistory: Boolean,
        tools: JSONArray
    ): BrainResult {
        var last: BrainResult = BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no Gemini model")
        for (model in geminiModels()) {
            when (val result = geminiOnce(provider, key, model, system, userText, includeHistory, tools)) {
                is BrainResult.Ok -> return result
                is BrainResult.Fail -> {
                    last = result
                    if (result.kind == BrainFailure.AUTH ||
                        result.kind == BrainFailure.NO_KEY ||
                        result.kind == BrainFailure.NETWORK
                    ) break
                }
            }
        }
        return last
    }

    /** OpenAI-style providers: Groq (and the disabled OpenRouter entry). */
    private fun openAiOnce(
        provider: Provider,
        key: String,
        model: String,
        system: String,
        userText: String,
        includeHistory: Boolean = true,
        tools: JSONArray = ToolRegistry.groqJson()
    ): BrainResult {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
        if (includeHistory) {
            for (turn in history) {
                messages.put(JSONObject().put("role", turn.role).put("content", turn.content))
            }
        }
        messages.put(JSONObject().put("role", "user").put("content", userText.take(400)))

        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.2)
            .put("max_tokens", 400)
            .put("tool_choice", "auto")
            .put("tools", tools)

        // OpenRouter can fail over between free models itself. Only `:free`
        // entries are sent, so a fallback never bills a paid model.
        if (provider.id == "openrouter") {
            val chain = openRouterModels()
            if (chain.size > 1) {
                body.put("models", JSONArray(chain.drop(1)))
            }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = URL(provider.endpoint).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 25_000
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            provider.extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != 200) {
                val text = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                Log.w(TAG, "${provider.id} HTTP $code: ${text?.take(200)}")
                return BrainResult.Fail(httpFailure(code), "HTTP $code")
            }
            val root = JSONObject(conn.inputStream.bufferedReader().readText())
            val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: return BrainResult.Fail(BrainFailure.BAD_RESPONSE, "no message")

            val calls = mutableListOf<Pair<String, JSONObject>>()
            val toolCalls = msg.optJSONArray("tool_calls")
            if (toolCalls != null) {
                for (i in 0 until toolCalls.length()) {
                    val fn = toolCalls.optJSONObject(i)?.optJSONObject("function") ?: continue
                    val name = fn.optString("name")
                    if (!ToolRegistry.exists(name)) continue
                    val args = runCatching {
                        JSONObject(fn.optString("arguments", "{}"))
                    }.getOrDefault(JSONObject())
                    calls += name to args
                }
            }
            if (calls.isNotEmpty()) {
                return BrainResult.Ok(BrainReply("call", "", calls, 0.92, provider.label))
            }
            val content = msg.optString("content", "").trim()
                .ifEmpty { msg.optJSONArray("content")?.joinText().orEmpty() }
            if (content.isNotBlank()) {
                return BrainResult.Ok(BrainReply("answer", content.take(600), emptyList(), 0.82, provider.label))
            }
            BrainResult.Ok(BrainReply("call", "", emptyList(), 0.5, provider.label))
        } catch (e: Exception) {
            Log.w(TAG, "${provider.id} request failed", e)
            BrainResult.Fail(BrainFailure.NETWORK, e.message ?: "network error")
        } finally {
            conn?.disconnect()
        }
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

    /** Gemini uses its own envelope but the same tool schema. */
    private fun geminiOnce(
        provider: Provider,
        key: String,
        model: String,
        system: String,
        userText: String,
        includeHistory: Boolean = true,
        tools: JSONArray = ToolRegistry.groqJson()
    ): BrainResult {
        val contents = JSONArray()
        if (includeHistory) {
            for (turn in history) {
                contents.put(
                    JSONObject()
                        .put("role", if (turn.role == "assistant") "model" else "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", turn.content)))
                )
            }
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userText.take(400))))
        )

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

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations)))
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 400))

        val url = String.format(Locale.US, provider.endpoint, model) + "?key=" + key
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 25_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != 200) {
                val text = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                Log.w(TAG, "gemini HTTP $code: ${text?.take(200)}")
                return BrainResult.Fail(httpFailure(code), "HTTP $code")
            }
            val root = JSONObject(conn.inputStream.bufferedReader().readText())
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
                    val name = fn.optString("name")
                    if (ToolRegistry.exists(name)) {
                        calls += name to (fn.optJSONObject("args") ?: JSONObject())
                    }
                }
                val t = part.optString("text")
                if (t.isNotBlank()) texts += t
            }
            if (calls.isNotEmpty()) {
                return BrainResult.Ok(BrainReply("call", "", calls, 0.9, provider.label))
            }
            if (texts.isNotEmpty()) {
                return BrainResult.Ok(
                    BrainReply("answer", texts.joinToString(" ").take(600), emptyList(), 0.8, provider.label)
                )
            }
            BrainResult.Ok(BrainReply("call", "", emptyList(), 0.5, provider.label))
        } catch (e: Exception) {
            Log.w(TAG, "gemini request failed", e)
            BrainResult.Fail(BrainFailure.NETWORK, e.message ?: "network error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpFailure(code: Int): BrainFailure = when (code) {
        401, 403 -> BrainFailure.AUTH
        402, 429 -> BrainFailure.RATE_LIMIT
        in 500..599 -> BrainFailure.SERVER
        else -> BrainFailure.BAD_RESPONSE
    }

    const val DEFAULT_OPENROUTER = "nvidia/nemotron-3-ultra-550b-a55b:free"

    /** Curated free, tool-capable OpenRouter models, tried in this order. */
    val DEFAULT_OPENROUTER_MODELS = listOf(
        "nvidia/nemotron-3-ultra-550b-a55b:free",
        "google/gemma-4-31b-it:free",
        "google/gemma-4-26b-a4b-it:free",
        "nvidia/nemotron-3.5-super-vl:free",
        "baidu/ernie-5.5-flash-preview:free",
        "nvidia/nemotron-3.5-lightning:free",
        "particle-ai/particle-1:free",
        "liquid/lfm-3-1.7b:free"
    )

    private const val MODELS_ENDPOINT = "https://openrouter.ai/api/v1/models"
    private const val KEY_ENDPOINT = "https://openrouter.ai/api/v1/key"

    const val DEFAULT_GEMINI = "gemini-2.5-flash"

    /** Free AI Studio models, tried in this order. */
    val DEFAULT_GEMINI_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash"
    )
    const val DEFAULT_GROQ = "qwen/qwen3.8-27b"

    /** Groq models tried in order: strong primary, then a proven fallback. */
    val DEFAULT_GROQ_MODELS = listOf(
        "qwen/qwen3.8-27b",
        "openai/gpt-oss-120b"
    )
    const val DEFAULT_CEREBRAS = "llama-3.3-70b"
}
