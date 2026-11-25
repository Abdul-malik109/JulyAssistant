package com.july.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * A tiny, explicit health check for the Groq key so the UI can say why the
 * cloud brain is or is not working (missing key, bad key, no network).
 *
 * It only lists models: no command text, audio or screen content is sent.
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
            conn = URL("https://api.groq.com/openai/v1/models").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 8000
            conn.setRequestProperty("Authorization", "Bearer $key")
            when (conn.responseCode) {
                200 -> Status.OK to "Groq is reachable and the key works."
                401, 403 -> Status.AUTH_ERROR to "Groq rejected the key. Paste a new key in July."
                429 -> Status.RATE_LIMITED to "Groq is rate limiting this key. Try again later."
                else -> Status.NETWORK_ERROR to "Groq answered HTTP ${conn.responseCode}."
            }
        } catch (e: Exception) {
            Status.NETWORK_ERROR to "Could not reach Groq: ${e.message}"
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
