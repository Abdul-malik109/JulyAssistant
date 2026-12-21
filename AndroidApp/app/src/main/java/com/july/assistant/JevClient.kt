package com.july.assistant

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Client for the optional TypeSafe Jev (System One) co-processor.
 *
 * July uses four primitives:
 *  - [Primitive.CHOICE]  pick the best option among candidates (visual or text)
 *  - [Primitive.SCORE]   a 0..1 confidence score for a yes/no judgement
 *  - [Primitive.NOUL]    a binary allow/deny decision
 *  - [Primitive.BOX]     a normalised bounding box for a target control
 *
 * The wire format follows the TypeSafe System One API: one request carries a
 * `state` (text and/or images) plus a `questions` map, and the reply carries an
 * `answers` map keyed by the same question ids. The 2026 API replaced the
 * older flat `primitive`/`input` body, which the endpoint rejects with HTTP 400.
 *
 * Every network call returns null on failure, so July always falls back to
 * local logic when Jev is absent or the network is unavailable.
 */
object JevClient {

    const val ENDPOINT = "https://api.typesafe.ai/v1/systemone"
    const val VERSION = "jev-1.14.0"
    const val MODEL = "jev-latest"
    private const val TAG = "JulyJev"
    private const val IMAGE_HEADER = "TypeSafe-Danger-Zone-Images"

    /** Jev answers every question under this id in a one-question request. */
    private const val QUESTION_ID = "answer"

    /** Rubric used to turn a yes/no-ish judgement into a 0..1 score. */
    private val SCORE_LEVELS = listOf(
        "Definitely no",
        "Probably no",
        "Unclear",
        "Probably yes",
        "Definitely yes"
    )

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
        val optionMap = JSONObject()
        options.distinct().forEach { option -> optionMap.put(option, option) }
        val instructions = buildString {
            append(input)
            if (criteria.isNotBlank()) append(' ').append(criteria)
            if (hasImage(imageJpeg)) append(" The image is in `image`.")
        }
        val question = JSONObject()
            .put("type", Primitive.CHOICE.wire)
            .put("instructions", instructions)
            .put("criteria", optionMap)
        val root = ask(question, input.ifBlank { "Choose the best option." }, imageJpeg) ?: return null
        return parseChoice(answerObject(root), options)
    }

    /** Jev Score (0..1) for a yes/no question, optionally about a screenshot. */
    fun score(question: String, imageJpeg: ByteArray? = null): Double? {
        val instructions = buildString {
            append(question)
            if (hasImage(imageJpeg)) append(" The image is in `image`.")
        }
        val q = JSONObject()
            .put("type", Primitive.SCORE.wire)
            .put("instructions", instructions)
            .put("criteria", JSONArray().also { arr -> SCORE_LEVELS.forEach { arr.put(it) } })
        val root = ask(q, question.ifBlank { "Score this." }, imageJpeg) ?: return null
        return parseScoreFromAnswer(answerObject(root), SCORE_LEVELS.size)
    }

    /** Jev Noul binary decision. Null means no usable answer. */
    fun noul(question: String, imageJpeg: ByteArray? = null): Boolean? {
        val instructions = buildString {
            append(question)
            if (hasImage(imageJpeg)) append(" The image is in `image`.")
        }
        val q = JSONObject()
            .put("type", Primitive.NOUL.wire)
            .put("instructions", instructions)
        val root = ask(q, question.ifBlank { "Is this true?" }, imageJpeg) ?: return null
        return parseNoul(answerObject(root))
    }

    /** Jev Box locator for stubborn WebView / icon-only controls. */
    fun locate(target: String, imageJpeg: ByteArray?): BoxResult? {
        if (!hasImage(imageJpeg)) return null
        val q = JSONObject()
            .put("type", Primitive.BOX.wire)
            .put("instructions", "the $target in `image`")
        val root = ask(q, target.ifBlank { "the target control" }, imageJpeg) ?: return null
        return parseBox(answerObject(root))
    }

    /** One-off health check for the Settings card. */
    fun probe(): String {
        if (!configured()) return "No key saved"
        val started = System.currentTimeMillis()
        val q = JSONObject()
            .put("type", Primitive.NOUL.wire)
            .put("instructions", "Is this a connection test?")
        val body = JSONObject()
            .put("model", MODEL)
            .put("state", "This is a connection test.")
            .put("questions", JSONObject().put(QUESTION_ID, q))
        var conn: HttpURLConnection? = null
        return try {
            conn = open(body, images = false)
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

    private fun hasImage(jpeg: ByteArray?): Boolean = jpeg != null && jpeg.isNotEmpty()

    /**
     * Builds and sends one System One request:
     * `{ model, state, assets?, questions: { answer: {…} } }`.
     * Images travel as a base64 asset referenced from the state, with the
     * experimental images header that the API requires for Box/image calls.
     */
    private fun ask(question: JSONObject, stateText: String, imageJpeg: ByteArray?): JSONObject? {
        val body = JSONObject()
            .put("model", MODEL)
        val ref = UUID.randomUUID().toString()
        if (hasImage(imageJpeg)) {
            body.put("state", JSONObject().put("text", stateText).put("image", ref))
            body.put(
                "assets",
                JSONObject().put(
                    ref,
                    JSONObject()
                        .put("type", "image")
                        .put("format", "jpeg")
                        .put(
                            "data_base64",
                            Base64.encodeToString(imageJpeg, Base64.NO_WRAP)
                        )
                )
            )
        } else {
            body.put("state", stateText)
        }
        body.put("questions", JSONObject().put(QUESTION_ID, question))
        return post(body, images = hasImage(imageJpeg))
    }

    private fun post(body: JSONObject, images: Boolean): JSONObject? {
        if (!configured()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = open(body, images)
            val code = conn.responseCode
            val raw = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText()
            }.getOrNull().orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "Jev HTTP $code")
                return null
            }
            runCatching { JSONObject(raw) }.getOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Jev request failed (${e.javaClass.simpleName})")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun open(body: JSONObject, images: Boolean): HttpURLConnection {
        val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 1_500
        conn.readTimeout = 3_500
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer ${ApiKeys.get("jev")}")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        if (images) conn.setRequestProperty(IMAGE_HEADER, "true")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        return conn
    }

    private fun apiError(raw: String): String {
        val message = runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.optString("message")
                ?: root.optJSONObject("error")?.optString("detail")
                ?: root.optString("message")
                ?: root.optString("detail")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return message?.take(140) ?: "Jev error"
    }

    // ------------------------------------------------------------------ parsing

    /** The per-question answer object from a System One `answers` map. */
    private fun answerObject(root: JSONObject?): JSONObject? {
        if (root == null) return null
        root.optJSONObject("answers")
            ?.optJSONObject(QUESTION_ID)
            ?.let { if (it.length() > 0) return it }
        // Tolerate older/plain envelopes as well, so cached fixtures still parse.
        return unwrap(root)
    }

    /** Pulls the useful object out of `{ "result": { ... } }` style envelopes. */
    private fun unwrap(root: JSONObject?): JSONObject? {
        if (root == null) return null
        for (key in listOf("answers", "result", "data", "output", "response", "answer")) {
            val inner = root.optJSONObject(key)
            if (inner != null && inner.length() > 0) {
                inner.optJSONObject(QUESTION_ID)?.let { if (it.length() > 0) return it }
                return inner
            }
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
        // New API shape: pick the option with the highest probability.
        if (index < 0) {
            val probabilities = obj.optJSONObject("probabilities")
            if (probabilities != null) {
                var best = -1
                var bestValue = -1.0
                options.forEachIndexed { i, option ->
                    val p = probabilities.optDouble(option, -1.0)
                    if (p > bestValue) {
                        bestValue = p
                        best = i
                    }
                }
                if (best >= 0) index = best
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

    /**
     * Score as a plain 0..1 fraction. Kept for the tolerant legacy parser and
     * unit tests; [parseScoreFromAnswer] handles the rubric-index form.
     */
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

    /**
     * A Score answer returns the expected rubric position (0..levels-1) plus a
     * probability for each level. Convert that to 0..1 for July's thresholds.
     */
    fun parseScoreFromAnswer(root: JSONObject?, levels: Int): Double? {
        val obj = answerObject(root) ?: return null
        val count = maxOf(levels, 2)
        val probabilities = obj.optJSONObject("probabilities")
        if (probabilities != null && probabilities.length() > 0) {
            var weighted = 0.0
            var total = 0.0
            var maxIndex = 0
            for (i in 0 until count) {
                val p = probabilities.optDouble(i.toString(), 0.0)
                if (p > 0.0) {
                    weighted += i * p
                    total += p
                    maxIndex = maxOf(maxIndex, i)
                }
            }
            if (total > 0.0 && maxIndex > 0) {
                return (weighted / total / maxIndex).coerceIn(0.0, 1.0)
            }
        }
        val raw = numberAt(obj, "score", "value", "probability", "confidence")
            ?: return parseScore(obj)
        val maxIndex = maxOf(count - 1, 1)
        return when {
            raw < 0.0 -> 0.0
            raw <= 1.0 -> raw
            else -> (raw / maxIndex).coerceIn(0.0, 1.0)
        }
    }

    fun parseNoul(root: JSONObject?): Boolean? {
        val obj = unwrap(root) ?: return null
        for (key in listOf("noul", "result", "answer", "value", "decision", "allow", "safe", "pass")) {
            if (!obj.has(key)) continue
            when (val raw = obj.opt(key)) {
                is Boolean -> return raw
                is Number -> return raw.toDouble() >= 0.5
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
