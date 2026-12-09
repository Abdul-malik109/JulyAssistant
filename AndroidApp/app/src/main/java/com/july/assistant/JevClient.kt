package com.july.assistant

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Client for the optional TypeSafe Jev (jev-1.14.0) System One co-processor.
 *
 * July uses four primitives:
 *  - [Primitive.CHOICE]  pick the best option among candidates (visual or text)
 *  - [Primitive.SCORE]   a 0..1 confidence score for a yes/no judgement
 *  - [Primitive.NOUL]    a binary allow/deny decision
 *  - [Primitive.BOX]     a normalised bounding box for a target control
 *
 * The parser is deliberately tolerant: TypeSafe may wrap the answer in
 * `result`, `data`, `output` or `response`, and may return a label, an index or
 * a confidence under several common key names. Every network call returns null
 * on failure, so July always falls back to local logic when Jev is absent.
 */
object JevClient {

    const val ENDPOINT = "https://api.typesafe.ai/v1/systemone"
    const val VERSION = "jev-1.14.0"
    private const val TAG = "JulyJev"
    private const val EXP_HEADER = "X-TypeSafe-Experimental"

    enum class Primitive(val wire: String) {
        CHOICE("choice"), SCORE("score"), NOUL("noul"), BOX("box")
    }

    data class ChoiceResult(
        val index: Int,
        val label: String,
        val confidence: Double,
        val reason: String
    )

    data class BoxResult(
        val top: Float,
        val bottom: Float,
        val left: Float,
        val right: Float,
        val normalized: Boolean
    ) {
        fun centerX(screenWidth: Int): Float =
            if (normalized) (left + right) / 2f * screenWidth
            else (left + right) / 2f

        fun centerY(screenHeight: Int): Float =
            if (normalized) (top + bottom) / 2f * screenHeight
            else (top + bottom) / 2f

        fun looksUsable(): Boolean =
            right > left && bottom > top && left >= -0.01f && top >= -0.01f
    }

    fun configured(): Boolean = ApiKeys.get("jev").isNotBlank()

    // ------------------------------------------------------------------ public API

    /** Jev Choice with an optional screenshot. Returns null when unavailable. */
    fun choose(
        input: String,
        options: List<String>,
        criteria: String,
        imageJpeg: ByteArray? = null
    ): ChoiceResult? {
        if (options.isEmpty()) return null
        val body = JSONObject()
            .put("primitive", Primitive.CHOICE.wire)
            .put("input", JSONObject().put("text", input))
            .put(
                "options",
                JSONArray().also { arr -> options.forEach { arr.put(JSONObject().put("label", it)) } }
            )
            .put("criteria", criteria)
        attachImage(body, imageJpeg)
        val root = post(body, imageJpeg != null) ?: return null
        return parseChoice(root, options)
    }

    /** Jev Score (0..1) for a yes/no question, optionally about a screenshot. */
    fun score(question: String, imageJpeg: ByteArray? = null): Double? {
        val body = JSONObject()
            .put("primitive", Primitive.SCORE.wire)
            .put("input", JSONObject().put("text", question))
            .put("criteria", question)
        attachImage(body, imageJpeg)
        val root = post(body, imageJpeg != null) ?: return null
        return parseScore(root)
    }

    /** Jev Noul binary decision. Null means no usable answer. */
    fun noul(question: String, imageJpeg: ByteArray? = null): Boolean? {
        val body = JSONObject()
            .put("primitive", Primitive.NOUL.wire)
            .put("input", JSONObject().put("text", question))
            .put("question", question)
        attachImage(body, imageJpeg)
        val root = post(body, imageJpeg != null) ?: return null
        return parseNoul(root)
    }

    /** Jev Box locator for stubborn WebView / icon-only controls. */
    fun locate(target: String, imageJpeg: ByteArray?): BoxResult? {
        if (imageJpeg == null || imageJpeg.isEmpty()) return null
        val body = JSONObject()
            .put("primitive", Primitive.BOX.wire)
            .put("input", JSONObject().put("text", target))
            .put("target", target)
        attachImage(body, imageJpeg)
        val root = post(body, jpeg = true) ?: return null
        return parseBox(root)
    }

    /** One-off health check for the Settings card. */
    fun probe(): String {
        if (!configured()) return "No key saved"
        val started = System.currentTimeMillis()
        val body = JSONObject()
            .put("primitive", Primitive.NOUL.wire)
            .put("input", JSONObject().put("text", "Is this a connection test?"))
        var conn: HttpURLConnection? = null
        return try {
            conn = open(body, jpeg = false)
            val code = conn.responseCode
            val raw = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText()
            }.getOrNull().orEmpty()
            val ms = System.currentTimeMillis() - started
            if (code in 200..299) "Connected · $VERSION · ${ms}ms"
            else "HTTP $code · ${apiError(raw)}"
        } catch (e: Exception) {
            Log.w(TAG, "Jev probe failed", e)
            "No connection · ${e.message ?: "network error"}"
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun attachImage(body: JSONObject, jpeg: ByteArray?) {
        if (jpeg == null || jpeg.isEmpty()) return
        body.put(
            "image",
            JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        )
    }

    private fun post(body: JSONObject, jpeg: Boolean): JSONObject? {
        if (!configured()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = open(body, jpeg)
            val code = conn.responseCode
            val raw = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText()
            }.getOrNull().orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "Jev HTTP $code: ${apiError(raw)}")
                return null
            }
            runCatching { JSONObject(raw) }.getOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Jev request failed", e)
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun open(body: JSONObject, jpeg: Boolean): HttpURLConnection {
        val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 1_500
        conn.readTimeout = 3_500
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer ${ApiKeys.get("jev")}")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        if (jpeg) conn.setRequestProperty(EXP_HEADER, "true")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        return conn
    }

    private fun apiError(raw: String): String {
        val message = runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.optString("message")
                ?: root.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return message?.take(140) ?: "Jev error"
    }

    // ------------------------------------------------------------------ parsing

    /** Pulls the useful object out of `{ "result": { ... } }` style envelopes. */
    private fun unwrap(root: JSONObject?): JSONObject? {
        if (root == null) return null
        for (key in listOf("result", "data", "output", "response", "answer")) {
            val inner = root.optJSONObject(key)
            if (inner != null && inner.length() > 0) return inner
        }
        return root
    }

    private fun numberAt(obj: JSONObject, vararg keys: String): Double? {
        for (key in keys) {
            if (!obj.has(key)) continue
            val raw = obj.opt(key)
            val value = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            } ?: continue
            return value
        }
        return null
    }

    private fun stringAt(obj: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj.optString(key, "").trim()
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    /** Normalises a confidence that may arrive as 0..1 or 0..100. */
    fun normalizeConfidence(raw: Double?): Double {
        if (raw == null || raw.isNaN()) return 0.0
        val value = if (raw > 1.0) raw / 100.0 else raw
        return value.coerceIn(0.0, 1.0)
    }

    fun parseChoice(root: JSONObject?, options: List<String>): ChoiceResult? {
        val obj = unwrap(root) ?: return null
        val labelKeys = arrayOf("label", "choice", "selected", "winner", "option", "text", "value")
        val rawLabel = stringAt(obj, *labelKeys)
        var index = -1
        // Explicit index fields are 0-based; "winner"/"choice"/"answer" may be
        // either a 0-based index or a 1-based option number.
        val zeroBased = numberAt(obj, "index", "selected_index", "option_index", "choice_index")
        if (zeroBased != null && zeroBased >= 0 && zeroBased < options.size) {
            index = zeroBased.toInt()
        }
        if (index < 0) {
            val numericChoice = numberAt(obj, "winner", "choice", "answer")
            if (numericChoice != null) {
                val n = numericChoice.toInt()
                index = when {
                    n in 1..options.size -> n - 1
                    n in 0..options.lastIndex -> n
                    else -> -1
                }
            }
        }
        if (index < 0 && rawLabel.isNotEmpty()) {
            val exact = options.indexOfFirst { it.equals(rawLabel, ignoreCase = true) }
            if (exact >= 0) {
                index = exact
            } else {
                // Numeric label such as "2" or "Option 2".
                val digits = Regex("\\d+").find(rawLabel)?.value?.toIntOrNull()
                if (digits != null && digits in 1..options.size) index = digits - 1
            }
        }
        val label = when {
            index in options.indices -> options[index]
            rawLabel.isNotEmpty() -> rawLabel
            else -> return null
        }
        if (index < 0) index = options.indexOfFirst { it.equals(label, ignoreCase = true) }
        if (index < 0) return null
        val confidence = normalizeConfidence(
            numberAt(obj, "confidence", "score", "probability", "certainty", "value")
        )
        val reason = stringAt(obj, "reason", "rationale", "explanation", "why", "message")
        return ChoiceResult(index, label, confidence, reason)
    }

    fun parseScore(root: JSONObject?): Double? {
        val obj = unwrap(root) ?: return null
        numberAt(obj, "score", "value", "probability", "confidence", "result", "answer")
            ?.let { return normalizeConfidence(it) }
        val text = stringAt(obj, "result", "answer", "label", "decision")
        if (text.isNotEmpty()) {
            val digits = Regex("[-+]?\\d+(?:\\.\\d+)?").find(text)?.value?.toDoubleOrNull()
            if (digits != null) return normalizeConfidence(digits)
        }
        return null
    }

    fun parseNoul(root: JSONObject?): Boolean? {
        val obj = unwrap(root) ?: return null
        for (key in listOf("result", "answer", "value", "decision", "allow", "safe", "pass")) {
            if (!obj.has(key)) continue
            when (val raw = obj.opt(key)) {
                is Boolean -> return raw
                is Number -> return raw.toInt() != 0
                is String -> {
                    val v = raw.trim().lowercase()
                    if (v in setOf("true", "yes", "allow", "safe", "pass", "ok")) return true
                    if (v in setOf("false", "no", "deny", "unsafe", "fail", "block")) return false
                }
            }
        }
        // A numeric score is a reasonable stand-in for a binary decision.
        parseScore(obj)?.let { return it >= 0.5 }
        return null
    }

    fun parseBox(root: JSONObject?): BoxResult? {
        val obj = unwrap(root) ?: return null
        val box = obj.optJSONObject("box")
            ?: obj.optJSONObject("bounds")
            ?: obj.optJSONObject("bbox")
            ?: obj.optJSONObject("rect")
            ?: obj.optJSONObject("coordinates")
        if (box != null) {
            val top = numberAt(box, "top", "y_min", "ymin", "min_y", "y1")
            val bottom = numberAt(box, "bottom", "y_max", "ymax", "max_y", "y2")
            val left = numberAt(box, "left", "x_min", "xmin", "min_x", "x1")
            val right = numberAt(box, "right", "x_max", "xmax", "max_x", "x2")
            if (top != null && bottom != null && left != null && right != null) {
                val values = listOf(top, bottom, left, right).map { it.toFloat() }
                val normalized = values.all { it in 0f..1f }
                return BoxResult(values[0], values[1], values[2], values[3], normalized)
            }
        }
        val arr = obj.optJSONArray("box")
            ?: obj.optJSONArray("bounds")
            ?: obj.optJSONArray("bbox")
            ?: obj.optJSONArray("coordinates")
            ?: obj.optJSONArray("result")
        if (arr != null && arr.length() >= 4) {
            val values = (0 until 4).map { arr.optDouble(it, Double.NaN).toFloat() }
            if (values.any { it.isNaN() }) return null
            // TypeSafe Box returns [top, bottom, left, right] normalised 0..1.
            val normalized = values.all { it in 0f..1f }
            return BoxResult(values[0], values[1], values[2], values[3], normalized)
        }
        return null
    }
}
