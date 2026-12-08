package com.july.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * A tiny, explicit health check for the Groq key so the UI can say why the
 * cloud brain is or is not working (missing key, bad key, no network).
 *
 * It sends one tiny chat completion ("ping") with a 64-token cap: reasoning
 * models can spend a handful of tokens thinking before they emit any text, so
 * a 5-token probe used to look like a broken key. Any HTTP 200 with a valid
 * `choices` array counts as a pass. No command text, audio or screen content
 * is ever sent.
 */
object GroqHealth {

    enum class Status { UNKNOWN, CHECKING, OK, NO_KEY, AUTH_ERROR, RATE_LIMITED, NETWORK_ERROR }

    val status = MutableStateFlow(Status.UNKNOWN)
    val detail = MutableStateFlow("")

    fun check(scope: CoroutineScope, context: Context) {
        if (status.value == Status.CHECKING) return
        GroqKey.init(context)
        val key = GroqKey.get()
        if (key.isEmpty()) {
            status.value = Status.NO_KEY
            detail.value = "No Groq key yet, so July is fully on-device."
            return
        }
        status.value = Status.CHECKING
        detail.value = "Checking…"
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCheck(key) }
            status.value = result.first
            detail.value = result.second
        }
    }

    private fun runCheck(key: String): Pair<Status, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("https://api.groq.com/openai/v1/chat/completions")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject()
                .put("model", Brain.modelFor("groq"))
                .put("temperature", 0)
                .put("max_tokens", 64)
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Reply with the single word OK.")
                    )
                )
            conn.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = runCatching { stream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
            when (code) {
                200 -> {
                    val choices = runCatching { JSONObject(raw).optJSONArray("choices") }.getOrNull()
                    if (choices != null && choices.length() > 0) {
                        Status.OK to "Groq is reachable and the key works."
                    } else {
                        Status.NETWORK_ERROR to "HTTP 200 but no choices in the reply."
                    }
                }
                401, 403 -> Status.AUTH_ERROR to
                    "401 Invalid Key · ${apiError(code, raw)}"
                429 -> Status.RATE_LIMITED to
                    "429 Quota Exceeded · ${apiError(code, raw)}"
                else -> Status.NETWORK_ERROR to
                    "HTTP $code · ${apiError(code, raw)}"
            }
        } catch (e: Exception) {
            Status.NETWORK_ERROR to "Could not reach Groq: ${e.message}"
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun apiError(code: Int, raw: String): String {
        val message = runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.optString("message")
                ?: root.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return message?.take(160) ?: "HTTP $code"
    }
}
