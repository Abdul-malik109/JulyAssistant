package com.july.assistant

import android.content.Context
import android.content.SharedPreferences

/**
 * The user's own people directory: the bridge between how they say a name and
 * how the contact is actually saved, plus an optional email address.
 *
 * Stored as plain text so it can be edited from the People tab:
 *
 *     Krishna | kissah / krishna | krishna@example.com
 *     Sudharson | sudhar-son / son / sudharson
 *     Hiridik Adersh | hiridik adersh / dik / hiridik | hiridikadersh@gmail.com
 *
 * Line format (backwards compatible with the old "name | aliases" lines):
 *
 *     saved contact name | spoken aliases (comma or slash separated) | optional email
 *
 * The left side is the name as saved in Contacts (used for phone calls,
 * WhatsApp and SMS). The middle is every word the user may actually say. The
 * optional third field is used directly by Gmail so STT spelling never has to
 * guess an address.
 */
object MyPeople {

    private const val FILE = "july_people"
    private const val KEY = "people"

    data class Entry(
        val contactName: String,
        val aliases: List<String> = emptyList(),
        val email: String? = null
    )

    const val HELP =
        "One person per line:  saved contact name | words you say | optional email\n" +
            "Example:\nKrishna | kissah / krishna\n" +
            "Hiridik Adersh | hiridik adersh / dik / hiridik | hiridikadersh@gmail.com"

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

    /** Writes structured entries back in the canonical pipe-delimited format. */
    fun saveEntries(entries: List<Entry>) {
        save(encode(entries))
    }

    fun encode(entries: List<Entry>): String = entries
        .map { it.contactName.trim() }
        .zip(entries)
        .filter { (name, _) -> name.isNotEmpty() }
        .joinToString("\n") { (name, entry) ->
            val aliases = entry.aliases
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" / ")
            val email = entry.email?.trim().orEmpty()
            if (email.isNotEmpty()) "$name | $aliases | $email" else "$name | $aliases"
        }

    fun entries(): List<Entry> = parse(raw())

    fun parse(text: String): List<Entry> {
        val out = mutableListOf<Entry>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split('|', limit = 3)
            val name = parts[0].trim()
            if (name.isEmpty()) continue
            val aliases = if (parts.size > 1) {
                parts[1].split(',', ';', '/')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            } else {
                emptyList()
            }
            val email = parts.getOrNull(2)
                ?.trim()
                ?.takeIf { it.contains('@') }
            out.add(Entry(name, aliases, email))
        }
        return out
    }

    /**
     * Best matching directory entries for the spoken text, best first. An
     * exact normalised alias ("sudhar-son", "sudharson", "SON") beats a fuzzy
     * one, so the saved contact always resolves the way the user intended.
     */
    fun match(spoken: String): List<Entry> = rank(entries(), spoken)

    /** Pure ranking over a supplied directory, used by tests and callers. */
    fun rank(entries: List<Entry>, spoken: String): List<Entry> {
        if (spoken.isBlank()) return emptyList()
        return entries
            .map { entry -> entry to score(entry, spoken) }
            .filter { it.second >= Names.MATCH_THRESHOLD }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    /** The best entry from [entries] for [spoken], or null. */
    fun resolve(entries: List<Entry>, spoken: String): Entry? =
        rank(entries, spoken).firstOrNull()

    /** Contact names from the directory that the spoken text refers to. */
    fun find(spoken: String): List<String> =
        match(spoken).map { it.contactName }.distinct()

    /** The single best entry for [spoken], or null when nothing is close. */
    fun entryFor(spoken: String): Entry? = match(spoken).firstOrNull()

    /** The saved email for [spoken], or null when none is configured. */
    fun emailFor(spoken: String): String? =
        match(spoken).firstOrNull { !it.email.isNullOrBlank() }?.email

    private fun score(entry: Entry, spoken: String): Double {
        val query = Names.normalize(spoken)
        if (query.isEmpty()) return 0.0
        val candidates = entry.aliases + entry.contactName
        if (candidates.any { Names.normalize(it) == query }) return 1.0
        return candidates.maxOfOrNull { Names.score(it, spoken) } ?: 0.0
    }
}
