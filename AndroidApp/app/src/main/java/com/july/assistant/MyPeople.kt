package com.july.assistant

import android.content.Context
import android.content.SharedPreferences

/**
 * The user's own people directory: the bridge between how they say a name and
 * how the contact is actually saved.
 *
 * Stored as plain text so it can be edited from the home screen:
 *
 *     Sudhar-son | sudharson, sudhar son
 *     Sai SRM    | sai srm, sai
 *     Sai MGCV   | sai mgcv
 *     Krishna    | krishna, krish
 *
 * The left side is the name as saved in Contacts (used for WhatsApp search and
 * dialling). The right side is every word the user may actually say.
 */
object MyPeople {

    private const val FILE = "july_people"
    private const val KEY = "people"

    data class Entry(val contactName: String, val aliases: List<String>)

    const val HELP =
        "One person per line:  saved contact name | words you say\n" +
            "Example:\nSudhar-son | sudharson, sudhar son\nSai SRM | sai srm, sai\n" +
            "Sai MGCV | sai mgcv, sai"

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
    }

    fun raw(): String = prefs?.getString(KEY, "") ?: ""

    fun save(text: String) {
        prefs?.edit()?.putString(KEY, text)?.apply()
    }

    fun entries(): List<Entry> = parse(raw())

    fun parse(text: String): List<Entry> {
        val out = mutableListOf<Entry>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split('|', limit = 2)
            val name = parts[0].trim()
            if (name.isEmpty()) continue
            val aliases = if (parts.size > 1) {
                parts[1].split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                emptyList()
            }
            out.add(Entry(name, aliases))
        }
        return out
    }

    /**
     * Contact names from the directory that the spoken text refers to, best
     * first. Empty when the user has not configured the person.
     */
    fun find(spoken: String): List<String> {
        if (spoken.isBlank()) return emptyList()
        return entries()
            .map { entry ->
                val best = (entry.aliases + entry.contactName)
                    .maxOfOrNull { Names.score(it, spoken) } ?: 0.0
                entry.contactName to best
            }
            .filter { it.second >= Names.MATCH_THRESHOLD }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
    }
}
