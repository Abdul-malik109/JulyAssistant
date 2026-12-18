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

    /** Which strict tier of [resolveCall] produced a result. */
    enum class CallTier { EXACT, RECENT, CANDIDATES, NONE }

    /**
     * Outcome of the three-tier outgoing-call resolver.
     *
     * EXACT      - a saved name or MyPeople alias matched exactly; ask before dialling.
     * RECENT     - no exact contact, but one strong recent caller sounds like the request.
     * CANDIDATES - several plausible people; read them out and let the user choose.
     */
    data class CallResolution(
        val tier: CallTier,
        val matches: List<Match>
    ) {
        val best: Match? get() = matches.firstOrNull()
    }

    /** Hard caps so a pathological address book/call log cannot stall a command. */
    private const val MAX_ROWS = 8000
    private const val MAX_CALL_ROWS = 500

    /** Two distinct people closer than this stay ambiguous and must be asked about. */
    private const val AMBIGUITY_GAP = 0.08

    /** A recent caller must sound at least this close to the spoken name. */
    private const val RECENT_MATCH_MIN = 0.75

    /** One clear recent match this confident is offered as "did you mean…?". */
    private const val RECENT_STRONG = 0.80

    /** Tier 3 deliberately stays short: reading out more than three names is noise. */
    const val MAX_CALL_CANDIDATES = 3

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

    /**
     * Strict three-tier resolution for an outgoing "call <name>" request.
     *
     * All inputs are already-loaded snapshots so this stays a pure, JVM-testable
     * decision:
     *  1. [contacts] with a display name exactly equal to [spoken] or to one of
     *     the user's [exactNames] aliases.
     *  2. [recent] call-log entries scored with [Names] (phonetic + Levenshtein),
     *     accepted only when one match is clearly ahead of the rest.
     *  3. The top [MAX_CALL_CANDIDATES] plausible contacts, never a silent guess.
     */
    fun resolveCall(
        spoken: String,
        contacts: List<Match>,
        recent: List<Match> = emptyList(),
        exactNames: List<String> = emptyList()
    ): CallResolution {
        val query = spoken.trim()
        if (query.isEmpty()) return CallResolution(CallTier.NONE, emptyList())
        val aliases = exactNames.map { it.trim() }.filter { it.isNotEmpty() }

        val exact = contacts
            .filter { contact ->
                contact.name.equals(query, ignoreCase = true) ||
                    aliases.any { it.equals(contact.name, ignoreCase = true) }
            }
            .distinctBy { it.number }
        if (exact.isNotEmpty()) return CallResolution(CallTier.EXACT, exact)

        val scoredRecent = recent
            .map { match ->
                val nameScore = (listOf(query) + aliases)
                    .maxOfOrNull { Names.score(match.name, it) } ?: 0.0
                match.copy(score = maxOf(match.score, nameScore))
            }
            .filter { it.score >= RECENT_MATCH_MIN }
            .sortedByDescending { it.score }
            .distinctBy { it.number }

        val topRecent = scoredRecent.firstOrNull()
        if (topRecent != null && topRecent.score >= RECENT_STRONG) {
            val second = scoredRecent.getOrNull(1)
            if (second == null || topRecent.score - second.score >= AMBIGUITY_GAP) {
                return CallResolution(CallTier.RECENT, listOf(topRecent))
            }
        }

        val merged = LinkedHashMap<String, Match>()
        for (match in contacts + scoredRecent) {
            // Always rescore against the actual words; a caller may pass a
            // Match that was ranked for a different request.
            val score = (listOf(query) + aliases)
                .maxOfOrNull { Names.score(match.name, it) } ?: 0.0
            if (score < Names.MATCH_THRESHOLD) continue
            val candidate = match.copy(score = maxOf(score, match.score))
            val previous = merged[match.number]
            if (previous == null || candidate.score > previous.score) {
                merged[match.number] = candidate
            }
        }
        val candidates = merged.values
            .sortedByDescending { it.score }
            .take(MAX_CALL_CANDIDATES)
        return if (candidates.isEmpty()) {
            CallResolution(CallTier.NONE, emptyList())
        } else {
            CallResolution(CallTier.CANDIDATES, candidates)
        }
    }

    /**
     * Recently contacted people whose saved/cached name sounds like [spoken].
     * Requires READ_CALL_LOG; returns an empty list cleanly when it is denied.
     * Results are ordered by similarity and de-duplicated by number.
     */
    fun recentCallers(
        context: Context,
        spoken: String,
        exactNames: List<String> = emptyList(),
        limit: Int = 8
    ): List<Match> {
        val query = spoken.trim()
        if (query.isEmpty() || !hasCallLogPermission(context)) return emptyList()
        val contactNames = runCatching {
            loadAll(context).associate { phoneKey(it.number) to it.name }
        }.getOrDefault(emptyMap())
        val variants = listOf(query) + exactNames.filter { it.isNotBlank() }
        val found = LinkedHashMap<String, Match>()
        runCatching {
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.DATE
            )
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
                    if (key.isEmpty() || found.containsKey(key)) continue
                    val cached = c.getString(1)?.trim().orEmpty()
                    val name = cached.ifEmpty { contactNames[key].orEmpty() }
                    if (name.isEmpty() || name == number) continue
                    val score = variants.maxOfOrNull { Names.score(name, it) } ?: 0.0
                    if (score > 0.0) found[key] = Match(name, number, score)
                }
            }
        }
        return found.values.sortedByDescending { it.score }.take(limit)
    }

    /**
     * The best saved email address for [name], or null when contacts are not
     * readable or nobody matches. MyPeople aliases are checked as well, so
     * "make a mail to Hiridik" finds the address saved under another spelling.
     */
    data class EmailMatch(val name: String, val email: String, val score: Double = 0.0)

    fun findEmailByName(context: Context, name: String): EmailMatch? =
        findEmailsByName(context, name, limit = 1).firstOrNull()

    /**
     * Every plausible saved email for [name], best first. A string that already
     * looks like an address is returned as-is without touching contacts.
     */
    fun findEmailsByName(context: Context, name: String, limit: Int = 3): List<EmailMatch> {
        val query = name.trim()
        if (query.isEmpty()) return emptyList()
        val direct = EmailHelper.emailOrNull(query)
        if (direct != null) return listOf(EmailMatch(query, direct, 1.0))
        // A saved MyPeople email wins over Contacts so a nickname like
        // "hiridik adersh" never depends on STT spelling the address correctly.
        MyPeople.emailFor(query)?.let { saved ->
            return listOf(EmailMatch(query, saved, 1.0))
        }
        if (!hasPermission(context)) return emptyList()

        val wanted = (listOf(query) + MyPeople.find(query)).distinct()
        val found = LinkedHashMap<String, EmailMatch>()
        runCatching {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { c ->
                var rows = 0
                while (c.moveToNext() && rows < MAX_ROWS) {
                    rows++
                    val address = c.getString(1)?.trim().orEmpty()
                    if (address.isEmpty() || !address.contains('@')) continue
                    val display = c.getString(0)?.trim().orEmpty()
                        .ifEmpty { address.substringBefore('@') }
                    val score = wanted.maxOfOrNull { Names.score(display, it) } ?: 0.0
                    if (score < Names.MATCH_THRESHOLD) continue
                    val key = address.lowercase()
                    val previous = found[key]
                    if (previous == null || score > previous.score) {
                        found[key] = EmailMatch(display, address, score)
                    }
                }
            }
        }
        return found.values.sortedByDescending { it.score }.take(limit)
    }

    /**
     * Display name for an incoming number, or null when it is not a saved
     * contact or hidden. Never returns the raw number as a name.
     */
    fun displayNameForNumber(context: Context, number: String?): String? {
        val raw = number?.trim().orEmpty()
        if (raw.isEmpty() || raw == "-1" || raw.equals("unknown", ignoreCase = true)) {
            return null
        }
        val key = phoneKey(raw)
        if (key.isEmpty()) return null
        if (!hasPermission(context)) return null
        return runCatching {
            loadAll(context).firstOrNull {
                phoneKey(it.number) == key && it.name != it.number
            }?.name
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Exact case-insensitive name matches win over fuzzy ones. When the user
     * says "Kissah" and both "Kissah" and "Kissah 2" exist, the exact contact
     * is chosen without a disambiguation prompt. If two different people still
     * share the exact name, the original list is returned so the caller can ask.
     */
    fun preferExact(
        matches: List<Match>,
        spoken: String,
        exactNames: List<String> = emptyList()
    ): List<Match> {
        if (matches.size < 2) return matches
        val query = Names.normalize(spoken)
        val targets = exactNames.map { Names.normalize(it) }.filter { it.isNotEmpty() }
        if (query.isEmpty() && targets.isEmpty()) return matches
        val exact = matches.filter { match ->
            val name = Names.normalize(match.name)
            name == query || (targets.isNotEmpty() && targets.any { it == name })
        }
        val distinctNames = exact.map { Names.normalize(it.name) }.distinct()
        return if (exact.isNotEmpty() && distinctNames.size == 1) exact else matches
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
