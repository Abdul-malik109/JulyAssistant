package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactsHelper {

    /** One dialable contact entry. */
    data class Match(val name: String, val number: String)

    /** Hard cap so a pathological address book cannot stall a command. */
    private const val MAX_ROWS = 8000

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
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
            val cleaned = query.replace(Regex("[^+0-9]"), "")
            if (cleaned.isEmpty()) return emptyList()
            return listOf(Match(query, cleaned))
        }

        if (!hasPermission(context)) return emptyList()

        val rows = loadAll(context)
        val scored = mutableListOf<Pair<Match, Double>>()
        for (row in rows) {
            var score = Names.score(row.name, query)
            // Let "98765" find "9876543210" when the user says a partial number.
            if (score == 0.0 && digits.length >= 4 && row.number.contains(digits)) {
                score = 0.82
            }
            if (score >= Names.MATCH_THRESHOLD) scored.add(row to score)
        }

        return scored
            .sortedWith(
                compareByDescending<Pair<Match, Double>> { it.second }
                    .thenByDescending { it.first.name.equals(query, ignoreCase = true) }
                    .thenBy { it.first.name.length }
            )
            .map { it.first }
            .distinctBy { it.number }
            .take(limit)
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
}
