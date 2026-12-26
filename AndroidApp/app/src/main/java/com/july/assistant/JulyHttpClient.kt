package com.july.assistant

import java.net.HttpURLConnection
import java.net.URL

/**
 * Single shared, ultra-thin HTTP client wrapper reused across the 3 BYOK slots
 * (Brain LLM, STT, TTS) as well as Jev and Vision helpers.
 *
 * Keeps zero extra third-party dependencies on 4 GB RAM phones, enforces
 * HTTPS-only connections, disables caching, and centralises timeouts and
 * guaranteed disconnect cleanup.
 */
object JulyHttpClient {

    const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
    const val DEFAULT_READ_TIMEOUT_MS = 30_000

    data class Response(val code: Int, val body: String)

    /** Opens a configured [HttpURLConnection] without allowing cleartext HTTP. */
    fun open(
        url: String,
        method: String = "POST",
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        headers: Map<String, String> = emptyMap(),
        doOutput: Boolean = method != "GET"
    ): HttpURLConnection {
        require(url.startsWith("https://", ignoreCase = true)) {
            "HTTPS required for outbound requests"
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        conn.doOutput = doOutput
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /** Executes a GET/POST request reading the body as UTF-8 text and disconnecting safely. */
    fun executeText(
        url: String,
        method: String = "POST",
        bodyBytes: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
    ): Response {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                url = url,
                method = method,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                headers = headers,
                doOutput = bodyBytes != null
            )
            if (bodyBytes != null) {
                conn.outputStream.use { it.write(bodyBytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = runCatching { stream?.bufferedReader(Charsets.UTF_8)?.readText() }
                .getOrNull()
                .orEmpty()
            Response(code, text)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
