package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * Resolves a spoken name to a real phone number completely on the device,
 * before any messaging app is opened.
 *
 * Ranking combines:
 *  - fuzzy name matching (Names.kt), which understands "sudharson" vs "Sudhar-son";
 *  - the user's alias directory (MyPeople.kt), applied by the caller;
 *  - recent call frequency/recency from CallLog when READ_CALL_LOG is granted.
 *
 * Nothing here touches the network. If the call log is unavailable the name
 * match still works exactly as before.
 */
object ContactsHelper {

    /** One dialable contact entry. [score] is the ranking confidence (0..1). */
    data class Match(
        val name: String,
        val number: String,
        val score: Double = 0.0
    )

    /** Hard caps so a pathological address book/call log cannot stall a command. */
    private const val MAX_ROWS = 8000
    private const val MAX_CALL_ROWS = 500

    /** Two distinct people closer than this stay ambiguous and must be asked about. */
    private const val AMBIGUITY_GAP = 0.08

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * READ_CALL_LOG is optional. When it is missing the ranking simply falls back
     * to name matching, so July keeps working on phones that never grant it.
     */
    fun hasCallLogPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Resolves a spoken name or a raw phone number to the most likely dialable
     * number. Returns null when there is no permission or no match.
     */
    fun lookup(context: Context, nameOrNumber: String): String? =
        findAll(context, nameOrNumber).firstOrNull()?.number

    /**
     * Returns every plausible match, best first. The caller uses this to ask
     * "which one?" when a name is ambiguous instead of guessing.
     *
     * Matching is done in Kotlin rather than SQL because people save names as
     * "Sudhar-son" or "Krishna SRM" while the recogniser returns "sudharson"
     * and "krishna s r m". Normalising and fuzzy-scoring both sides catches
     * those without a single wrong dial.
     */
    fun findAll(context: Context, nameOrNumber: String, limit: Int = 6): List<Match> {
        val query = nameOrNumber.trim()
        if (query.isEmpty()) return emptyList()

        val digits = query.filter { it.isDigit() }
        val looksLikeNumber = digits.length >= 6 &&
            query.count { it.isDigit() } >= query.length - 3
        if (looksLikeNumber) {
            val cleaned = normalizeNumber(query)
            if (cleaned.isEmpty()) return emptyList()
            return listOf(Match(query, cleaned, 1.0))
        }

        if (!hasPermission(context)) return emptyList()

        val callStats = loadCallStats(context)
        val rows = loadAll(context)
        val scored = mutableListOf<Pair<Match, Double>>()
        for (row in rows) {
            var score = Names.score(row.name, query)
            // Let "98765" find "9876543210" when the user says a partial number.
            if (score == 0.0 && digits.length >= 4 && row.number.contains(digits)) {
                score = 0.82
            }
            if (score < Names.MATCH_THRESHOLD) continue
            // A number the user actually calls is far more likely to be the one
            // they mean than a same-named contact they never speak to.
            val stat = callStats[phoneKey(row.number)]
            if (stat != null) {
                val frequency = minOf(0.12, stat.count * 0.03)
                val recency = recencyBonus(stat.lastCalled)
                score = minOf(1.0, score + frequency + recency)
            }
            scored.add(row to score)
        }

        return scored
            .sortedWith(
                compareByDescending<Pair<Match, Double>> { it.second }
                    .thenByDescending { it.first.name.equals(query, ignoreCase = true) }
                    .thenByDescending { callStats[phoneKey(it.first.number)]?.count ?: 0 }
                    .thenBy { it.first.name.length }
            )
            .map { (match, score) -> match.copy(score = score) }
            .distinctBy { it.number }
            .take(limit)
    }

    /**
     * True when two or more *different people* are close enough that guessing
     * would be rude or wrong. Multiple saved numbers for one person are not
     * ambiguous: the call log already picked the best one.
     */
    fun isAmbiguous(matches: List<Match>): Boolean {
        val distinctNumbers = matches.map { it.number }.distinct()
        if (distinctNumbers.size < 2) return false
        val distinctNames = matches.map { Names.normalize(it.name) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (distinctNames.size < 2) return false
        val top = matches[0].score
        val second = matches.getOrNull(1)?.score ?: return false
        return top - second < AMBIGUITY_GAP
    }

    /** True when the spoken reply names one of the offered matches. */
    fun pick(matches: List<Match>, spoken: String): Match? {
        val text = spoken.lowercase().trim()
        if (text.isEmpty()) return null
        val scored = matches.mapNotNull { m ->
            val score = Names.score(m.name, text)
            if (score >= 0.8) m to score else null
        }
        return scored.maxByOrNull { it.second }?.first
    }

    /**
     * Normalises a number to E.164-style digits (no "+"), defaulting to India.
     * Returns "" when there are no usable digits.
     *
     * Examples: "98765 43210" -> "919876543210"; "09876543210" ->
     * "919876543210"; "09876543210" -> "919876543210"; "+91 98765 43210" ->
     * "919876543210"; "+1 415 555 0100" -> "14155550100".
     */
    fun normalizeNumber(raw: String, defaultCountry: String = "91"): String {
        var digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        if (raw.contains("+")) {
            // Already international: trust the country code as spoken.
            return digits
        }
        if (digits.startsWith("00")) digits = digits.substring(2)
        // Indian trunk prefix: 0 + 10-digit mobile.
        if (digits.length == 11 && digits.startsWith("0")) digits = digits.substring(1)
        return when {
            digits.length == 10 -> defaultCountry + digits
            digits.length == 12 && digits.startsWith(defaultCountry) -> digits
            else -> digits
        }
    }

    private fun phoneKey(number: String): String {
        val digits = number.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else digits
    }

    private fun recencyBonus(lastCalled: Long): Double {
        if (lastCalled <= 0L) return 0.0
        val days = (System.currentTimeMillis() - lastCalled) / 86_400_000.0
        return when {
            days <= 1 -> 0.10
            days <= 7 -> 0.07
            days <= 30 -> 0.04
            days <= 180 -> 0.02
            else -> 0.0
        }
    }

    private fun loadAll(context: Context): List<Match> {
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val out = LinkedHashMap<String, Match>()
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                var rows = 0
                while (c.moveToNext() && rows < MAX_ROWS) {
                    rows++
                    val name = c.getString(0)?.trim() ?: ""
                    val number = c.getString(1) ?: continue
                    val clean = number.replace(Regex("[^+0-9]"), "")
                    if (clean.length < 3) continue
                    out.putIfAbsent(clean, Match(name.ifBlank { clean }, clean))
                }
            }
        }
        return out.values.toList()
    }

    private data class CallStat(val count: Int, val lastCalled: Long)

    /** Recent outgoing/incoming calls grouped by the last 10 digits. */
    private fun loadCallStats(context: Context): Map<String, CallStat> {
        if (!hasCallLogPermission(context)) return emptyMap()
        val out = HashMap<String, CallStat>()
        runCatching {
            val projection = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE)
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                var rows = 0
                while (c.moveToNext() && rows < MAX_CALL_ROWS) {
                    rows++
                    val number = c.getString(0) ?: continue
                    val key = phoneKey(number)
                    if (key.isEmpty()) continue
                    val date = c.getLong(1)
                    val previous = out[key]
                    out[key] = if (previous == null) {
                        CallStat(1, date)
                    } else {
                        CallStat(previous.count + 1, maxOf(previous.lastCalled, date))
                    }
                }
            }
        }
        return out
    }
}
