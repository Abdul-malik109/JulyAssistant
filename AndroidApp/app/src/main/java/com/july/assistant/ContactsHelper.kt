package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactsHelper {

    /** One dialable contact entry. */
    data class Match(val name: String, val number: String)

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

        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection =
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
                "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val args = arrayOf("%$query%", "%${digits.ifEmpty { query }}%")

        val seen = linkedMapOf<String, Match>()
        context.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.trim() ?: ""
                val number = c.getString(1) ?: continue
                val clean = number.replace(Regex("[^+0-9]"), "")
                if (clean.length < 3) continue
                val key = clean
                if (!seen.containsKey(key)) {
                    seen[key] = Match(name.ifBlank { clean }, clean)
                }
            }
        }

        return seen.values
            .sortedWith(
                compareByDescending<Match> { it.name.equals(query, ignoreCase = true) }
                    .thenByDescending { it.name.startsWith(query, ignoreCase = true) }
                    .thenBy { it.name.length }
            )
            .take(limit)
    }

    /** True when the spoken reply names one of the offered matches. */
    fun pick(matches: List<Match>, spoken: String): Match? {
        val text = spoken.lowercase().trim()
        if (text.isEmpty()) return null
        val exact = matches.firstOrNull { it.name.lowercase() == text }
        if (exact != null) return exact

        val words = text.split(Regex("\\W+")).filter { it.length > 1 }
        val scored = matches.mapNotNull { m ->
            val name = m.name.lowercase()
            val score = when {
                name.contains(text) || text.contains(name) -> 100
                else -> name.split(Regex("\\W+")).count { part -> part.length > 2 && part in words } * 10
            }
            if (score > 0) m to score else null
        }
        return scored.maxByOrNull { it.second }?.first
    }
}
