package com.july.assistant

import android.content.Context
import android.content.Intent
import kotlin.math.pow
import kotlin.math.roundToInt
import java.util.Calendar
import java.util.Locale

/**
 * Pure automation decisions, kept out of Android code so they can be unit
 * tested on the JVM.
 */
object MusicRouting {

    const val DEFAULT_APP = "Echo Music"

    /**
     * An explicitly named app always wins. Otherwise the user's configured
     * default is used, falling back to Echo Music.
     */
    fun targetApp(explicit: String?, configured: String?): String {
        val named = explicit?.trim().orEmpty()
        if (named.isNotEmpty()) return named
        val configuredName = configured?.trim().orEmpty()
        return configuredName.ifEmpty { DEFAULT_APP }
    }

    /**
     * Resolves the app to use when the configured default may no longer be
     * installed (for example Echo was uninstalled after Spotify was installed).
     * An explicitly named app is never replaced.
     */
    fun resolveMusicApp(
        explicit: String?,
        configured: String?,
        installed: (String) -> Boolean
    ): String {
        val named = explicit?.trim().orEmpty()
        if (named.isNotEmpty()) return named
        val configuredName = configured?.trim().orEmpty()
        if (configuredName.isNotEmpty() && installed(configuredName)) return configuredName
        for (candidate in listOf("Spotify", "YouTube Music", "Echo Music")) {
            if (candidate == configuredName) continue
            if (installed(candidate)) return candidate
        }
        return configuredName.ifEmpty { DEFAULT_APP }
    }

    // --------------------------------------------------------------- YouTube

    /**
     * Parsed form of a YouTube playback request. YouTube titles are long and
     * pipe/bracket-separated, so the raw voice query must never be compared to
     * the full title as a whole. [titleTokens] are the core words that must
     * appear in order, while [numberToken] pins an episode/vlog number.
     */
    data class YouTubeSearchSpec(
        val rawQuery: String,
        val searchQuery: String,
        val titleTokens: List<String>,
        val numberToken: String?,
        val wantsRecent: Boolean
    )

    private val YOUTUBE_RECENCY_PHRASES = listOf(
        "most recent", "recent video", "latest video", "new video", "newest video",
        "recent vlog", "latest vlog", "newest vlog", "recent upload", "latest upload",
        "newest upload"
    )

    private val YOUTUBE_STOPWORDS = setOf(
        "the", "a", "an", "my", "me", "please", "play", "song", "songs", "track",
        "video", "videos", "official", "full", "no", "number", "episode", "ep",
        "latest", "recent", "newest", "new", "most", "on", "in", "by", "of", "and",
        "for", "from", "this", "that", "with", "to", "youtube"
    )

    /**
     * Turns a spoken request into a YouTube search phrase and a tolerant title
     * matcher. Recency phrases are stripped so "vj siddhu vlogs recent video"
     * searches for "vj siddhu vlogs"; episode numbers are pulled out so
     * "vlog no 589", "ep 589" and "#589" all match a title formatted "#589".
     */
    fun parseYouTubeQuery(rawQuery: String): YouTubeSearchSpec {
        val raw = rawQuery.trim()
        var working = raw
        var wantsRecent = false
        for (phrase in YOUTUBE_RECENCY_PHRASES) {
            val re = Regex(Regex.escape(phrase), RegexOption.IGNORE_CASE)
            if (re.containsMatchIn(working)) {
                wantsRecent = true
                working = re.replace(working, " ")
            }
        }
        if (!wantsRecent) {
            val trailing = Regex("\\b(?:recent|latest|newest)\\s*$", RegexOption.IGNORE_CASE)
            if (trailing.containsMatchIn(working)) {
                wantsRecent = true
                working = trailing.replace(working, " ")
            }
        }
        if (wantsRecent) {
            // "latest video of <channel>" / "recent upload from <channel>".
            working = working.replace(
                Regex("^\\s*(?:of|from|on|by)\\s+", RegexOption.IGNORE_CASE),
                " "
            )
        }
        var numberToken: String? = null
        val number = Regex(
            "(?:\\b(?:vlog|episode|ep)\\.?\\s*(?:no\\.?|number)?\\s*|#)(\\d{1,4})\\b",
            RegexOption.IGNORE_CASE
        ).find(working)
        if (number != null) {
            numberToken = number.groupValues[1]
            // "vlog no 589" searches better as "vlog 589".
            working = working.replace(
                Regex("\\b(?:no\\.?|number)\\s*(?=\\d)", RegexOption.IGNORE_CASE),
                " "
            )
        }
        val searchQuery = working.replace(Regex("\\s+"), " ")
            .trim()
            .trim('-', '–', '—', '|', '•', ',', '.', ' ')
        val tokens = distinctYouTubeTokens(
            youtubeTokens(searchQuery).filter { numberToken == null || it != numberToken }
        )
        return YouTubeSearchSpec(
            rawQuery = raw,
            searchQuery = searchQuery.ifEmpty { raw },
            titleTokens = tokens,
            numberToken = numberToken,
            wantsRecent = wantsRecent
        )
    }

    /** True when [title] is the video described by [spec]. */
    fun youtubeTitleMatches(spec: YouTubeSearchSpec, title: String): Boolean {
        if (spec.titleTokens.isEmpty()) return false
        val full = youtubeTokens(title)
        val primary = youtubeTokens(youtubePrimarySegment(title))
        val ordered = orderedContains(full, spec.titleTokens) ||
            orderedContains(primary, spec.titleTokens)
        if (!ordered) return false
        val number = spec.numberToken ?: return true
        return Regex("(?<!\\d)${Regex.escape(number)}(?!\\d)")
            .containsMatchIn(title.lowercase(Locale.US))
    }

    /** The meaningful prefix before YouTube's `|`, `•`, ` - `, `(` or `[`. */
    fun youtubePrimarySegment(title: String): String =
        title.split(Regex("\\s*[|•]\\s*|\\s+[-–—]\\s+|\\(|\\["))
            .firstOrNull()
            ?.trim()
            .orEmpty()

    private fun youtubeTokens(text: String): List<String> =
        text.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(' ')
            .filter { it.length >= 2 && it !in YOUTUBE_STOPWORDS }
            .distinct()

    /** Collapses near-duplicates such as "vlog" and "vlogs". */
    private fun distinctYouTubeTokens(tokens: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (token in tokens) {
            if (out.any { it == token || it.startsWith(token) || token.startsWith(it) }) continue
            out.add(token)
        }
        return out
    }

    /** All [wanted] tokens appear in order inside [candidate]. */
    private fun orderedContains(candidate: List<String>, wanted: List<String>): Boolean {
        if (wanted.isEmpty() || candidate.isEmpty()) return false
        var index = 0
        for (token in wanted) {
            var found = false
            while (index < candidate.size) {
                val next = candidate[index++]
                if (next == token || next.startsWith(token) || token.startsWith(next)) {
                    found = true
                    break
                }
            }
            if (!found) return false
        }
        return true
    }
}

/**
 * State for the voice-recorder handoff.
 *
 * July pauses its microphone the moment an external recorder starts and only
 * resumes when the recording stops (no active recordings) or the user leaves
 * the recorder app. A short grace period prevents the transient launcher screen
 * from ending the handoff immediately after launch.
 */
object RecorderGate {

    const val GRACE_MS = 2_500L
    const val STOP_GRACE_MS = 3_000L

    fun shouldResumeAfterLeave(
        paused: Boolean,
        foregroundSeen: Boolean,
        foregroundPackage: String?,
        recorderPackage: String?,
        elapsedMs: Long
    ): Boolean {
        if (!paused || !foregroundSeen) return false
        if (elapsedMs < GRACE_MS) return false
        if (recorderPackage.isNullOrBlank()) return false
        return foregroundPackage != recorderPackage
    }

    fun shouldResumeAfterStop(
        paused: Boolean,
        activeRecordings: Int,
        elapsedMs: Long
    ): Boolean = paused && activeRecordings == 0 && elapsedMs > STOP_GRACE_MS
}

/**
 * Normalises Google account identifiers so a spelled-out hint
 * ("m-e-e-r-a-n-a-i-r-7-2") and an email ("meeranair72@gmail.com") both
 * match the same account row.
 */
object DriveAccounts {
    private val STOP_WORDS = setOf(
        "google", "account", "switch", "to", "signed", "in", "as", "use", "gmail", "com"
    )

    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.lowercase(Locale.US)
            .replace("@gmail.com", "")
            .replace("@googlemail.com", "")
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun tokens(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lowercase(Locale.US)
            .replace("@gmail.com", " ")
            .replace("@googlemail.com", " ")
            .split(Regex("[^a-z0-9]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in STOP_WORDS }
    }

    /**
     * Scores how well [candidate] (an account label/email on the picker)
     * matches the spoken [hint]. Handles spelled-out letters, reordered names,
     * and speech-recognition phonetic slips ("meera nair 72", "true meera").
     */
    fun score(hint: String?, candidate: String?): Double {
        val h = normalize(hint)
        val c = normalize(candidate)
        if (h.length < 3 || c.isEmpty()) return 0.0
        if (c == h) return 1.0

        val hintDigits = h.filter { it.isDigit() }
        val candDigits = c.filter { it.isDigit() }
        if (hintDigits.isNotEmpty() && candDigits.isNotEmpty() &&
            !candDigits.contains(hintDigits) && !hintDigits.contains(candDigits)
        ) {
            // Different numeric suffix (e.g. user72 vs user99) should not collide.
            return 0.0
        }

        if (c.contains(h) || h.contains(c)) return 0.94

        // Anagram of letters ("Meera Nair" vs "meeranair").
        val hintLetters = h.filter { it.isLetter() }
        val candidateLetters = c.filter { it.isLetter() }
        if (hintLetters.length >= 5 && hintLetters.length == candidateLetters.length &&
            hintLetters.toCharArray().sorted() == candidateLetters.toCharArray().sorted()
        ) {
            return 0.90
        }

        var best = maxOf(
            Names.score(candidate.orEmpty(), hint.orEmpty()),
            Names.similarity(hintLetters, candidateLetters),
            Names.phoneticSimilarity(hintLetters, candidateLetters)
        )

        val hTokens = tokens(hint).filter { it.length >= 2 }
        val cTokens = tokens(candidate).filter { it.length >= 2 }
        if (hTokens.isNotEmpty() && cTokens.isNotEmpty()) {
            val matched = hTokens.count { ht ->
                cTokens.any { ct ->
                    ct == ht || ct.contains(ht) || ht.contains(ct) ||
                        Names.similarity(ht, ct) >= 0.72 ||
                        Names.phoneticSimilarity(ht, ct) >= 0.78
                }
            }
            if (matched > 0) {
                val coverage = matched.toDouble() / hTokens.size
                // Also match joined hint against individual candidate parts or vice versa.
                best = maxOf(best, 0.58 + 0.32 * coverage)
            }
        }
        return if (best >= 0.72) best else 0.0
    }

    fun matches(hint: String?, candidate: String?): Boolean = score(hint, candidate) >= 0.72
}

/**
 * Decides whether "switch account" belongs to Gmail or Drive.
 *
 * The old default was always Drive, so "go to gmail and switch to Meera Nair"
 * opened Drive. An explicit target wins; otherwise Gmail wins when it is in the
 * foreground, named in the command, or named in an earlier step of the same
 * multi-step command. Everything else keeps the existing Drive behaviour.
 */
object GoogleAccountTarget {

    const val GMAIL = "gmail"
    const val DRIVE = "drive"

    private val GMAIL_WORDS = Regex(
        "\\b(?:gmail|google\\s+mail|inbox|mail|email)\\b",
        RegexOption.IGNORE_CASE
    )

    /** "gmail"/"drive" from a tool argument, or null when absent/unclear. */
    fun explicitTarget(raw: String?): String? {
        val text = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (text.isEmpty()) return null
        return when {
            text.contains(DRIVE) -> DRIVE
            text.contains(GMAIL) || text.contains("mail") -> GMAIL
            else -> null
        }
    }

    fun mentionsGmail(text: String?): Boolean =
        !text.isNullOrBlank() && GMAIL_WORDS.containsMatchIn(text)

    fun infer(
        explicit: String?,
        commandText: String?,
        foregroundPackage: String?,
        previousSteps: List<String> = emptyList()
    ): String {
        explicitTarget(explicit)?.let { return it }
        if (foregroundPackage == "com.google.android.gm") return GMAIL
        if (mentionsGmail(commandText)) return GMAIL
        if (previousSteps.any { mentionsGmail(it) }) return GMAIL
        return DRIVE
    }
}

/**
 * Turns dictated email addresses into real ones and keeps email drafting
 * decisions out of Android code so they can be unit-tested.
 *
 * Speech recognisers rarely return an address: "karthikadersh at the rate
 * gmail dot co dot in" is the normal input, and people also spell the local
 * part as "k-a-r-t-h-i-k-a-d-e-r-s-h".
 */
object EmailHelper {

    private val AT = Regex(
        "\\s+(?:at\\s+the\\s+rate|at\\s+rate|at\\s+sign|at)\\s+",
        RegexOption.IGNORE_CASE
    )
    private val DOT = Regex("\\s+dot\\s+", RegexOption.IGNORE_CASE)
    private val VALID = Regex("^[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}$")

    /** "k-a-r-t-h-i-k" and "k. a. r. t" -> one word. */
    private fun collapseSpelled(input: String): String {
        val tokens = input.trim().split(Regex("\\s+"))
        if (tokens.size >= 4 && tokens.all { it.length == 1 && it[0].isLetterOrDigit() }) {
            return tokens.joinToString("")
        }
        return input.replace(Regex("\\b(?:[a-z0-9][-.]){2,}[a-z0-9]\\b")) { match ->
            match.value.replace(Regex("[-.]"), "")
        }
    }

    /**
     * Normalises a spoken address. Returns the cleaned string even when it is
     * not a valid address so the caller can show it back to the user.
     */
    fun normalizeSpokenEmail(raw: String?): String {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        s = collapseSpelled(s.lowercase(Locale.US).replace('’', '\''))
        s = s.replace(Regex("\\bunderscore\\b", RegexOption.IGNORE_CASE), "_")
            .replace(Regex("\\b(?:hyphen|dash)\\b", RegexOption.IGNORE_CASE), "-")
            .replace(Regex("\\bplus\\b", RegexOption.IGNORE_CASE), "+")
        s = s.replace(DOT, ".").replace(AT, "@")
        s = s.replace(Regex("\\s*@\\s*"), "@")
        s = s.replace(Regex("\\s*\\.\\s*"), ".")
        // Whatever spaces survive inside a spoken address ("hiri dikadersh")
        // are part of the address, never word breaks.
        if (s.contains('@')) {
            val at = s.indexOf('@')
            s = s.substring(0, at).replace(Regex("\\s+"), "") +
                "@" +
                s.substring(at + 1).replace(Regex("\\s+"), "")
        }
        return s.trim(' ', '.', ',', '"', '\'')
    }

    fun isEmail(value: String?): Boolean =
        value != null && VALID.matches(value.trim().lowercase(Locale.US))

    /** The address itself, or null when [value] is a spoken name. */
    fun emailOrNull(raw: String?): String? {
        val normalized = normalizeSpokenEmail(raw)
        return normalized.takeIf { isEmail(it) }
    }

    /** True when the text is clearly an address rather than a name. */
    fun looksSpokenEmail(raw: String?): Boolean {
        val text = raw?.lowercase(Locale.US).orEmpty()
        if (text.isBlank()) return false
        return text.contains('@') ||
            Regex("\\bat\\s+the\\s+rate\\b|\\bat\\s+rate\\b").containsMatchIn(text) ||
            (Regex("\\bat\\b").containsMatchIn(text) && Regex("\\bdot\\b").containsMatchIn(text))
    }

    /**
     * Account hints may be spoken addresses ("meera at the rate gmail dot
     * com") or plain names ("Meera Nair"). Only addresses are rewritten, so a
     * name still reaches DriveAccounts' fuzzy matcher intact.
     */
    fun normalizeAccountHint(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || !looksSpokenEmail(text)) return text
        return normalizeSpokenEmail(text)
    }
}

/**
 * Decides whether the account at the top of Gmail's picker is already the one
 * the user asked for. Both the display name ("Meera Nair") and the address
 * ("meeranair72@gmail.com") must match cleanly, using the same fuzzy scoring
 * the Drive account picker uses.
 */
object GmailAccountMatch {

    const val THRESHOLD = 0.78

    fun score(hint: String?, activeLabel: String?): Double =
        DriveAccounts.score(EmailHelper.normalizeAccountHint(hint), activeLabel)

    /** Best score and label across the header lines of the active account. */
    fun best(hint: String?, activeLabels: List<String>): Pair<Double, String?> {
        var best = 0.0
        var bestLabel: String? = null
        for (label in activeLabels) {
            val s = score(hint, label)
            if (s > best) {
                best = s
                bestLabel = label
            }
        }
        // A picker can split the name and address across two nodes.
        if (best < THRESHOLD && activeLabels.size > 1) {
            val joined = activeLabels.joinToString(" ")
            val s = score(hint, joined)
            if (s > best) {
                best = s
                bestLabel = joined
            }
        }
        return best to bestLabel
    }

    fun matches(hint: String?, activeLabels: List<String>): Boolean =
        best(hint, activeLabels).first >= THRESHOLD
}

/**
 * Builds a brand-new Gmail draft from the user's spoken context. Pure so the
 * unit tests can prove the To, Subject and Body reach the mailto: URI without
 * ever asking for a sender account.
 */
object GmailDraftComposer {

    data class Draft(val recipient: String, val subject: String, val body: String)

    /** True only when the user gave neither a subject nor a message. */
    fun needsContent(subject: String?, message: String?): Boolean =
        subject.isNullOrBlank() && message.isNullOrBlank()

    fun compose(
        recipient: String,
        subject: String?,
        message: String?,
        modelSubject: String?,
        modelBody: String?
    ): Draft {
        val casual = message?.trim().orEmpty()
            .ifBlank { subject?.trim().orEmpty() }
        val fallbackSubject = subject?.trim().orEmpty()
            .ifBlank { EmailComposer.subjectFor(casual) }
        val finalSubject = subject?.trim().orEmpty().ifBlank {
            modelSubject?.trim().orEmpty().ifBlank { fallbackSubject }
        }
        val body = modelBody?.trim().orEmpty()
            .ifBlank { EmailComposer.fallbackFormal(casual) }
        return Draft(recipient.trim(), finalSubject, body)
    }

    /** `mailto:` URI with all three fields populated for Gmail. */
    fun mailto(draft: Draft): String =
        "mailto:${encode(draft.recipient)}?subject=${encode(draft.subject)}" +
            "&body=${encode(draft.body)}"

    private fun encode(raw: String): String =
        java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
}

/**
 * The unread list July just read from Gmail, kept in memory only. Sensitive
 * messages (banking, OTP, password resets) are filtered out before they reach
 * this cache, so nothing private is repeated or sent to a cloud model.
 */
object GmailSessionCache {

    /** A follow-up question 20–30 seconds later must still hit this cache. */
    const val TTL_MS = 10 * 60_000L

    data class Item(
        val index: Int,
        val sender: String,
        val subject: String,
        val snippet: String
    )

    private var items: List<Item> = emptyList()
    private var skippedSensitive = 0
    private var savedAt = 0L

    fun save(
        rows: List<Item>,
        sensitiveCount: Int,
        now: Long = System.currentTimeMillis()
    ) {
        items = rows
            .filter { it.sender.isNotBlank() || it.subject.isNotBlank() }
            .distinctBy { (it.sender + "|" + it.subject).lowercase(Locale.US) }
            .take(100)
            .mapIndexed { index, item -> item.copy(index = index + 1) }
        skippedSensitive = sensitiveCount
        savedAt = now
    }

    fun clear() {
        items = emptyList()
        skippedSensitive = 0
        savedAt = 0L
    }

    /**
     * Drops a stale cache after [TTL_MS]. Unrelated voice turns never clear it,
     * so "what is from Jia from Unstop" still resolves half a minute later.
     */
    private fun fresh(now: Long = System.currentTimeMillis()): List<Item> {
        val hasData = items.isNotEmpty() || skippedSensitive > 0
        if (hasData && savedAt > 0L && now - savedAt > TTL_MS) clear()
        return items
    }

    fun all(now: Long = System.currentTimeMillis()): List<Item> = fresh(now)
    fun isEmpty(): Boolean = fresh().isEmpty()
    fun size(): Int = fresh().size
    fun skippedCount(): Int {
        fresh()
        return skippedSensitive
    }

    /** "LinkedIn" / "Kumar" without the address and trailing noise. */
    fun cleanSender(raw: String): String {
        var s = raw.substringBefore('\n').substringBefore('<')
            .trim().trim('"', '\'', ',', ' ')
        s = s.replace(Regex("\\s+"), " ")
        // Gmail shows "Name, me" on some compact rows.
        s = s.replace(Regex(",\\s*me\\b", RegexOption.IGNORE_CASE), "").trim()
        if (s.length > 40) s = s.take(40).trim()
        return s.ifEmpty { "an unknown sender" }
    }

    fun groupCounts(): List<Pair<String, Int>> =
        fresh().groupBy { cleanSender(it.sender) }
            .mapValues { it.value.size }
            .entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

    private val ORDINAL_WORDS = mapOf(
        "first" to 1, "1st" to 1, "one" to 1,
        "second" to 2, "2nd" to 2, "two" to 2,
        "third" to 3, "3rd" to 3, "three" to 3,
        "fourth" to 4, "4th" to 4, "four" to 4,
        "fifth" to 5, "5th" to 5, "five" to 5
    )

    /** "first mail" -> 1, "last one" -> the last cached index. */
    fun ordinalOf(hint: String?): Int? {
        val cached = fresh()
        if (hint.isNullOrBlank() || cached.isEmpty()) return null
        val text = hint.lowercase(Locale.US)
        if (Regex("\\b(?:last|latest|newest|bottom)\\b").containsMatchIn(text)) {
            return cached.size
        }
        val word = Regex(
            "\\b(first|1st|one|second|2nd|two|third|3rd|three|fourth|4th|four|fifth|5th|five)\\b"
        ).find(text)?.groupValues?.get(1)
        if (word != null) return ORDINAL_WORDS[word]
        val digit = Regex("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s*(?:mail|email|message|one|item)?\\b")
            .find(text)?.groupValues?.get(1)?.toIntOrNull()
        return digit?.takeIf { it in 1..cached.size }
    }

    private val TOPIC_STOP = setOf(
        "the", "a", "an", "mail", "email", "message", "one", "ones", "about",
        "regarding", "with", "from", "that", "this", "please", "draft", "reply",
        "to", "and", "can", "we", "is", "are", "was", "were", "it", "its"
    )

    private fun topicScore(hint: String, item: Item): Double {
        val tokens = hint.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in TOPIC_STOP }
        val hay = (item.subject + " " + item.snippet + " " + cleanSender(item.sender))
            .lowercase(Locale.US)
        if (tokens.isEmpty() || hay.isBlank()) return 0.0
        val coverage = tokens.count { hay.contains(it) }.toDouble() / tokens.size
        val fuzzy = Names.score(item.subject, hint)
        return maxOf(coverage * 0.92, fuzzy)
    }

    /** Splits "Jia from Unstop" / "Jia via Unstop" into searchable parts. */
    fun compoundParts(hint: String?): List<String> {
        val raw = hint?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(Regex("\\s+(?:from|via|on)\\s+", RegexOption.IGNORE_CASE))
            .map { it.trim(' ', '.', ',', '!', '?', '"', '\'') }
            .filter { it.length >= 2 }
    }

    /** Free-text Gmail query for a compound hint: "Jia from Unstop" -> "Jia Unstop". */
    fun searchQuery(hint: String?): String {
        val parts = compoundParts(hint)
        return if (parts.isEmpty()) hint?.trim().orEmpty() else parts.joinToString(" ")
    }

    /** Both the sender and the platform must match the same cached email. */
    private fun compoundScore(parts: List<String>, item: Item): Double {
        val hay = (item.sender + " " + item.subject + " " + item.snippet)
            .lowercase(Locale.US)
        val scores = parts.map { part ->
            val p = part.lowercase(Locale.US)
            val direct = if (hay.contains(p)) 1.0 else 0.0
            maxOf(
                direct,
                Names.score(cleanSender(item.sender), part),
                Names.score(item.subject, part)
            )
        }
        val min = scores.minOrNull() ?: 0.0
        return if (min >= 0.5) scores.average() else 0.0
    }

    /**
     * Every cached message that matches [hint], best first. Ordinals and
     * sender names are exact-ish; topics use word coverage plus fuzzy scoring.
     * Compound hints ("Jia from Unstop") are scored across sender, subject and
     * snippet so the platform token is not ignored.
     */
    fun resolveAll(hint: String?): List<Item> {
        val cached = fresh()
        if (hint.isNullOrBlank() || cached.isEmpty()) return emptyList()
        val text = hint.trim()
        ordinalOf(text)?.let { ordinal ->
            return listOfNotNull(cached.getOrNull(ordinal - 1))
        }
        val parts = compoundParts(text)
        if (parts.size >= 2) {
            val compound = cached
                .map { it to compoundScore(parts, it) }
                .filter { it.second >= 0.72 }
                .sortedByDescending { it.second }
                .map { it.first }
            if (compound.isNotEmpty()) return compound
        }
        val bySender = cached.filter {
            Names.score(cleanSender(it.sender), text) >= Names.MATCH_THRESHOLD
        }
        if (bySender.isNotEmpty()) return bySender
        return cached
            .map { it to topicScore(text, it) }
            .filter { it.second >= 0.45 }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    fun resolve(hint: String?): Item? = resolveAll(hint).firstOrNull()
}

/**
 * Deterministic fallbacks for the formal email polisher. The cloud model does
 * the real rewriting; these keep drafts usable when every provider is down and
 * are fully unit-testable.
 */
object EmailComposer {

    private val SHORTHAND = mapOf(
        "tmrw" to "tomorrow", "tmr" to "tomorrow", "pls" to "please",
        "plz" to "please", "im" to "I am", "u" to "you", "ur" to "your",
        "r" to "are", "thx" to "thank you", "btw" to "by the way",
        "asap" to "as soon as possible"
    )

    /** Minimal grammar repair, used only when the Brain is unavailable. */
    fun fallbackFormal(casual: String): String {
        var s = casual.trim()
        if (s.isEmpty()) return ""
        for ((short, full) in SHORTHAND) {
            s = s.replace(Regex("(?i)\\b${Regex.escape(short)}\\b"), full)
        }
        s = s.replace(Regex("(?i)\\bi\\b"), "I")
        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.isNotEmpty()) s = s[0].uppercase() + s.substring(1)
        if (s.isNotEmpty() && s.last() !in ".!?") s += "."
        return s
    }

    /** A short, clean subject line derived from the user's topic. */
    fun subjectFor(topic: String): String {
        var s = topic.trim()
            .replace(Regex("^(?:say|saying|that|about|regarding|tell (?:him|her|them))\\s+",
                RegexOption.IGNORE_CASE), "")
            .trim(' ', '.', ',', '"', '\'')
        if (s.isEmpty()) return "Hello"
        s = s.replace(Regex("\\s+"), " ")
        if (s.length > 70) {
            val cut = s.lastIndexOf(' ', 70)
            s = if (cut > 20) s.substring(0, cut) else s.take(70)
        }
        return s.replaceFirstChar { it.uppercase(Locale.US) }
    }

    /**
     * Keeps a spoken summary to the requested word budget and one sentence.
     * Used for both the model's line and the offline fallback.
     */
    fun capWords(text: String?, maxWords: Int = 18): String {
        var s = text?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        s = s.trim('"', '\'', '-', ' ')
        if (s.isEmpty()) return ""
        val words = s.split(' ').filter { it.isNotEmpty() }
        if (words.size > maxWords) {
            s = words.take(maxWords).joinToString(" ").trimEnd(',', ';', ':')
        }
        if (s.isNotEmpty() && s.last() !in ".!?") s += "."
        return s
    }

    /** Offline one-liner: "{Sender}: {trimmed subject}". */
    fun fallbackEmailLine(sender: String?, subject: String?): String {
        val name = GmailSessionCache.cleanSender(sender.orEmpty())
        val topic = subject.orEmpty().replace(Regex("\\s+"), " ").trim().trimEnd('.', '!', '?')
        return capWords(if (topic.isBlank()) "$name sent a message" else "$name: $topic")
    }

    /**
     * Reads the model's numbered lines ("1. ...", "2) ...") into exactly
     * [count] slots. Missing lines stay empty so the caller can fall back per
     * message instead of dropping a whole summary.
     */
    fun parseSummaryLines(raw: String?, count: Int): List<String> {
        if (count <= 0) return emptyList()
        val slots = MutableList(count) { "" }
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return slots
        val unnumbered = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val match = Regex("^(\\d{1,2})[.)\\-:]\\s*(.+)$").find(trimmed)
            if (match != null) {
                val index = match.groupValues[1].toIntOrNull()?.minus(1) ?: continue
                if (index in 0 until count && slots[index].isBlank()) {
                    slots[index] = capWords(match.groupValues[2])
                }
            } else if (!trimmed.startsWith("#")) {
                unnumbered += trimmed
            }
        }
        if (slots.all { it.isBlank() }) {
            unnumbered.take(count).forEachIndexed { index, line ->
                slots[index] = capWords(
                    line.replace(
                        Regex("^(?:email|mail)\\s+\\d+\\s*[-:]\\s*", RegexOption.IGNORE_CASE),
                        ""
                    )
                )
            }
        }
        return slots
    }

    /**
     * Reads a model reply shaped as:
     *
     *     Subject: ...
     *     ...
     *     Body text
     *
     * Falls back to [fallbackSubject] and the whole reply as the body.
     */
    fun parseComposed(raw: String?, fallbackSubject: String): Pair<String, String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return fallbackSubject to ""
        val lines = text.lines()
        val subjectLine = lines.firstOrNull {
            it.trim().lowercase(Locale.US).startsWith("subject:")
        }
        val subject = subjectLine
            ?.substringAfter(':')?.trim()?.trim('"', '\'')
            ?.takeIf { it.isNotEmpty() }
            ?: fallbackSubject
        val body = if (subjectLine != null) {
            val rest = lines.dropWhile { it != subjectLine }
                .drop(1)
                .joinToString("\n")
                .trim()
                .removePrefix("Body:").trim()
            rest
        } else {
            text
        }
        return subject to body
    }
}

/**
 * Matches a spoken playlist name against a visible playlist label, ignoring
 * case, punctuation and filler words. "my gym mix" matches "Gym Mix".
 */
object PlaylistMatch {
    private val STOP = setOf(
        "the", "a", "an", "my", "me", "playlist", "playlists", "songs", "song",
        "play", "from", "please"
    )

    private fun tokens(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(' ')
            .filter { it.length >= 2 && it !in STOP }
            .toSet()

    fun matches(spoken: String?, label: String?): Boolean {
        if (spoken.isNullOrBlank() || label.isNullOrBlank()) return false
        val a = tokens(spoken)
        val b = tokens(label)
        if (a.isEmpty() || b.isEmpty()) {
            return spoken.trim().equals(label.trim(), ignoreCase = true)
        }
        if (spoken.trim().contains(label.trim(), ignoreCase = true) ||
            label.trim().contains(spoken.trim(), ignoreCase = true)
        ) {
            return true
        }
        // Every spoken word should appear in the label (order independent).
        return a.all { token -> b.any { it == token || it.startsWith(token) || token.startsWith(it) } }
    }
}

/**
 * Android's brightness slider is perceptual (gamma-shaped), not linear. Maps a
 * human-facing 0–100 % request onto the system's 1–255 brightness scale so the
 * number July reports matches the Quick Settings slider.
 */
object BrightnessCurve {
    fun toSystem(levelPercent: Int): Int {
        val normalized = (levelPercent.coerceIn(1, 100) / 100.0).pow(0.85)
        return (normalized * 255).roundToInt().coerceIn(1, 255)
    }

    fun toPercent(systemValue: Int): Int {
        val v = systemValue.coerceIn(0, 255)
        if (v == 0) return 0
        return ((v / 255.0).pow(1.0 / 0.85) * 100.0).roundToInt().coerceIn(1, 100)
    }
}

/**
 * Natural English names for internal snake_case tile identifiers. July must
 * never speak "battery underscore saver" out loud.
 */
object SpokenLabels {

    private val TILES = mapOf(
        "battery_saver" to "battery saver",
        "power_saving" to "battery saver",
        "dark_mode" to "dark mode",
        "dark_theme" to "dark mode",
        "auto_rotate" to "auto-rotate",
        "mobile_data" to "mobile data",
        "airplane_mode" to "airplane mode",
        "flight_mode" to "airplane mode",
        "night_light" to "night light",
        "screen_timeout" to "screen timeout",
        "do_not_disturb" to "Do Not Disturb",
        "wi_fi" to "Wi-Fi",
        "wifi" to "Wi-Fi",
        "nfc" to "NFC",
        "gps" to "location"
    )

    fun tile(raw: String?): String {
        val key = raw?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return ""
        return TILES[key] ?: key.replace('_', ' ').trim()
    }
}

/**
 * Extracts one or more app names from "clear Settings and Drive from recent
 * apps". Returns null when the sentence is not a recents command and an empty
 * list when it means "clear every recent app".
 */
object RecentApps {

    private val CLEAR = Regex(
        "\\b(?:close|clear|remove|dismiss|kill)\\s+(?:the\\s+)?(.+?)\\s+" +
            "(?:from\\s+|in\\s+|out\\s+of\\s+)?(?:recent\\s+apps?|recents?|recent\\s+tasks?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val ALL = setOf("all", "everything", "every app", "all apps", "every app")
    private val APP_SUFFIX = Regex(
        "\\s+(?:app|application|apps|applications)$",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT = Regex("\\s*(?:,|\\band\\b|&)\\s*", RegexOption.IGNORE_CASE)

    fun parse(text: String): List<String>? {
        val raw = CLEAR.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val cleaned = raw.replace(APP_SUFFIX, "").trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.lowercase() in ALL) return emptyList()
        val names = SPLIT.split(cleaned)
            .map { it.replace(APP_SUFFIX, "").trim() }
            .filter { it.isNotEmpty() }
        return names.ifEmpty { null }
    }
}

/**
 * Finds every launcher app whose visible label matches a spoken name. Two
 * different apps with the same label ("Gallery", "Music", "Notes", "Recorder")
 * are reported as a conflict instead of guessing one.
 *
 * The label matching is pure so it can be unit-tested; [findMatchingLauncherApps]
 * is the thin Android query on top of it.
 */
object PackageResolver {

    data class Launchable(val label: String, val packageName: String)

    sealed class Result {
        data class Single(val app: Launchable) : Result()
        data class Conflict(val apps: List<Launchable>) : Result()
        object None : Result()
    }

    private val STRIP_PREFIX = Regex(
        "^(?:please\\s+)?(?:open|launch|start|run|go\\s+to|the)\\s+",
        RegexOption.IGNORE_CASE
    )

    private fun normalize(raw: String?): String =
        raw.orEmpty().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun cleanQuery(raw: String?): String =
        normalize(raw?.replace(STRIP_PREFIX, ""))

    private fun score(query: String, label: String): Double {
        if (query.isEmpty() || label.isEmpty()) return 0.0
        if (label == query) return 1.0
        if (label.startsWith(query)) return 0.92
        if (label.contains(query)) return 0.86
        if (query.length >= 4 && query.contains(label)) return 0.78
        val qTokens = query.split(' ').filter { it.isNotEmpty() }
        val lTokens = label.split(' ').filter { it.isNotEmpty() }
        if (qTokens.isNotEmpty() && qTokens.all { q ->
                lTokens.any { it == q || it.startsWith(q) || q.startsWith(it) }
            }
        ) return 0.75
        return 0.0
    }

    /** Every distinct app whose label matches [spokenName] well enough to launch. */
    fun matching(spokenName: String?, apps: List<Launchable>): List<Launchable> {
        val q = cleanQuery(spokenName)
        if (q.length < 3) {
            return apps.filter { normalize(it.label) == q }.distinctBy { it.packageName }
        }
        return apps
            .filter { score(q, normalize(it.label)) >= 0.72 }
            .distinctBy { it.packageName }
            .sortedWith(compareByDescending<Launchable> {
                score(q, normalize(it.label))
            }.thenBy { it.label })
    }

    fun resolve(spokenName: String?, apps: List<Launchable>): Result {
        val matches = matching(spokenName, apps)
        return when {
            matches.isEmpty() -> Result.None
            matches.size == 1 -> Result.Single(matches.first())
            else -> Result.Conflict(matches)
        }
    }

    /**
     * Queries every launchable activity and returns the distinct matches for
     * [spokenName]. Sensitive banking/payment apps are never offered.
     */
    fun findMatchingLauncherApps(context: Context, spokenName: String): List<Launchable> {
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching {
            context.packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())
        val apps = activities.mapNotNull { ri ->
            val label = runCatching { ri.loadLabel(context.packageManager).toString() }
                .getOrDefault("")
            if (label.isBlank()) {
                null
            } else {
                Launchable(label.trim(), ri.activityInfo.packageName)
            }
        }.filterNot {
            ActionPolicy.isSensitivePackage(it.packageName) ||
                ActionPolicy.isSensitiveAppName(it.label)
        }
        return matching(spokenName, apps)
    }
}

/**
 * Resolves natural date text ("tomorrow", "December 20", "2026-01-15") into a
 * day, and formats a duration for the Clock timer UI. Kept pure for tests.
 */
object CalendarDates {

    private val WEEKDAYS = mapOf(
        "sunday" to Calendar.SUNDAY,
        "monday" to Calendar.MONDAY,
        "tuesday" to Calendar.TUESDAY,
        "wednesday" to Calendar.WEDNESDAY,
        "thursday" to Calendar.THURSDAY,
        "friday" to Calendar.FRIDAY,
        "saturday" to Calendar.SATURDAY
    )

    private val MONTHS = mapOf(
        "january" to Calendar.JANUARY, "jan" to Calendar.JANUARY,
        "february" to Calendar.FEBRUARY, "feb" to Calendar.FEBRUARY,
        "march" to Calendar.MARCH, "mar" to Calendar.MARCH,
        "april" to Calendar.APRIL, "apr" to Calendar.APRIL,
        "may" to Calendar.MAY,
        "june" to Calendar.JUNE, "jun" to Calendar.JUNE,
        "july" to Calendar.JULY, "jul" to Calendar.JULY,
        "august" to Calendar.AUGUST, "aug" to Calendar.AUGUST,
        "september" to Calendar.SEPTEMBER, "sep" to Calendar.SEPTEMBER,
        "october" to Calendar.OCTOBER, "oct" to Calendar.OCTOBER,
        "november" to Calendar.NOVEMBER, "nov" to Calendar.NOVEMBER,
        "december" to Calendar.DECEMBER, "dec" to Calendar.DECEMBER
    )

    /** A midnight-normalised copy of today, shifted by [text]. */
    fun resolve(text: String?, now: Calendar = Calendar.getInstance()): Calendar {
        val out = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val raw = text?.trim()?.lowercase(Locale.US).orEmpty()
        if (raw.isEmpty() || raw == "today" || raw == "tonight") return out
        when {
            raw.contains("day after tomorrow") -> out.add(Calendar.DAY_OF_MONTH, 2)
            raw.contains("tomorrow") || raw.contains("tmrw") -> out.add(Calendar.DAY_OF_MONTH, 1)
        }
        if (raw.contains("tomorrow") || raw.contains("tmrw") || raw.contains("today") ||
            raw.isEmpty()
        ) return out

        val iso = Regex("\\b(\\d{4})-(\\d{1,2})-(\\d{1,2})\\b").find(raw)
        if (iso != null) {
            val y = iso.groupValues[1].toInt()
            val m = iso.groupValues[2].toInt() - 1
            val d = iso.groupValues[3].toInt()
            if (m in 0..11 && d in 1..31) out.set(y, m, d)
            return out
        }

        val weekday = WEEKDAYS.entries.firstOrNull { raw.contains(it.key) }
        if (weekday != null) {
            var delta = (weekday.value - out.get(Calendar.DAY_OF_WEEK) + 7) % 7
            if (delta == 0) delta = 7
            out.add(Calendar.DAY_OF_MONTH, delta)
            return out
        }

        val month = MONTHS.entries.firstOrNull { Regex("\\b${it.key}\\b").containsMatchIn(raw) }
        if (month != null) {
            val day = Regex("\\b(\\d{1,2})(?:st|nd|rd|th)?\\b").find(raw)?.groupValues?.get(1)
                ?.toIntOrNull()
            val year = Regex("\\b(\\d{4})\\b").find(raw)?.groupValues?.get(1)?.toIntOrNull()
                ?: out.get(Calendar.YEAR)
            if (day != null && day in 1..31) {
                out.set(year, month.value, day)
                // "December 20" said in January means this coming December,
                // not eleven months ago. Compare against the supplied `now`
                // (not the wall clock) and keep today's date as today.
                val today = (now.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (year == now.get(Calendar.YEAR) && out.timeInMillis < today.timeInMillis) {
                    out.add(Calendar.YEAR, 1)
                }
            }
        }
        return out
    }
}

/**
 * Extracts a short alarm note from the purpose in a command. "for my morning
 * jogging" becomes "Morning Jog"; a bare time ("for 5 am tomorrow") yields an
 * empty string so no bogus label is attached.
 */
object AlarmNotes {

    private val PURPOSE = Regex(
        "\\b(?:for|to|because)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val TIME_OR_DAY_ONLY = Regex(
        "^\\s*(?:\\d{1,2}(?:\\s*[:.]\\s*\\d{2})?\\s*(?:a\\.?m\\.?|p\\.?m\\.?)?\\s*)?" +
            "(?:o'?clock\\s*)?(?:today|tomorrow|tmrw|morning|evening|night|tonight)?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val FILLER = Regex(
        "\\b(?:my|the|a|an|please|wake\\s+me\\s+up|wake\\s+up|so\\s+i\\s+can|i\\s+can|" +
            "i\\s+have\\s+to|have\\s+to|need\\s+to|going\\s+to|go\\s+to|in\\s+the|at\\s+the)\\b",
        RegexOption.IGNORE_CASE
    )
    private val DAY_TAIL = Regex(
        "\\s+(?:today|tomorrow|tmrw|tonight|morning|evening|night)\\s*$",
        RegexOption.IGNORE_CASE
    )

    fun parse(text: String?): String {
        val raw = text.orEmpty()
        if (raw.isBlank()) return ""
        val phrase = PURPOSE.findAll(raw)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull() ?: return ""
        if (TIME_OR_DAY_ONLY.matches(phrase)) return ""
        return noteFrom(phrase, raw)
    }

    private fun noteFrom(phrase: String, whole: String): String {
        val p = phrase.lowercase(Locale.US)
        val morning = whole.contains("morning", ignoreCase = true) ||
            p.contains("morning")
        return when {
            p.contains("jog") || p.contains("run") || p.contains("walk") ->
                if (morning) "Morning Jog" else "Workout"
            p.contains("gym") -> "Gym"
            p.contains("yoga") -> "Yoga"
            p.contains("medicine") || p.contains("tablet") || p.contains("pill") -> "Medicine"
            p.contains("meeting") -> "Meeting"
            p.contains("class") || p.contains("college") || p.contains("school") -> "Class"
            p.contains("work") || p.contains("office") -> "Work"
            else -> {
                var cleaned = phrase.replace(FILLER, " ")
                    .replace(DAY_TAIL, " ")
                    .replace(Regex("[^A-Za-z0-9 ]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val words = cleaned.split(' ').filter { it.isNotEmpty() }.take(3)
                if (words.isEmpty()) return ""
                cleaned = words.joinToString(" ") { w ->
                    w.replaceFirstChar { it.uppercase(Locale.US) }
                }
                cleaned
            }
        }
    }
}

/**
 * Parses "delete all timers" versus "delete the 5 minute timer" and keeps the
 * arithmetic out of Android code.
 */
object TimerDeleteRequest {

    data class Spec(val deleteAll: Boolean, val seconds: Int?)

    private val DELETE = Regex(
        "\\b(?:delete|remove|cancel|clear|stop|kill|dismiss|end)\\b",
        RegexOption.IGNORE_CASE
    )
    private val TIMER = Regex("\\btimers?\\b", RegexOption.IGNORE_CASE)
    private val ALL = Regex(
        "\\b(?:delete|remove|cancel|clear|stop|kill|dismiss|end)\\s+(?:all|every)\\b|" +
            "\\b(?:all|every)\\s+timers?\\b",
        RegexOption.IGNORE_CASE
    )
    private val DESTRUCTIVE = Regex(
        "\\b(?:delete|remove|erase|trash|clear|drop)\\b",
        RegexOption.IGNORE_CASE
    )
    private val DURATION = Regex(
        "(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isDeleteTimer(text: String?): Boolean {
        val t = text.orEmpty()
        return DELETE.containsMatchIn(t) && TIMER.containsMatchIn(t)
    }

    /**
     * Returns a spec only when the user clearly wants a delete: "all/ every
     * timers", a specific duration, or a destructive verb like "delete the
     * timer". Plain "dismiss/cancel/stop the timer" returns null so the
     * existing dismiss_timer flow keeps handling it.
     */
    fun parse(text: String?): Spec? {
        val t = text.orEmpty()
        if (!isDeleteTimer(t)) return null
        if (ALL.containsMatchIn(t)) return Spec(deleteAll = true, seconds = null)
        val seconds = durationSeconds(t)
        if (seconds != null) return Spec(deleteAll = false, seconds = seconds)
        if (DESTRUCTIVE.containsMatchIn(t)) return Spec(deleteAll = true, seconds = null)
        return null
    }

    fun durationSeconds(text: String?): Int? {
        var total = 0
        var found = false
        for (m in DURATION.findAll(text.orEmpty())) {
            val value = m.groupValues[1].toDoubleOrNull() ?: continue
            val unit = m.groupValues[2].lowercase(Locale.US)
            total += when {
                unit.startsWith("h") -> (value * 3600).toInt()
                unit.startsWith("m") -> (value * 60).toInt()
                else -> value.toInt()
            }
            found = true
        }
        return if (found) total else null
    }
}

/**
 * Direct numeric dialing. "call 9876543210" and "dial +91 98765 43210" must
 * bypass the phonebook entirely, while any name still takes the existing
 * three-tier contact resolution.
 */
object DirectDial {

    data class Target(val tel: String, val spoken: String, val digits: String)

    fun parse(raw: String?): Target? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        // A name, or a number mixed with words, is not a direct dial.
        if (text.any { it.isLetter() }) return null
        if (text.count { it.isDigit() } < 7) return null
        if (Regex("[^0-9+\\s()\\-.]").containsMatchIn(text)) return null
        val plus = text.startsWith("+") || Regex("\\+\\s*\\d").containsMatchIn(text)
        val digits = text.filter { it.isDigit() }
        if (digits.length < 7) return null
        val tel = if (plus) "+$digits" else digits
        return Target(tel, format(digits, plus), digits)
    }

    /** Spoken grouping: "98765 43210", "+91 98765 43210", "044 2345 6789". */
    fun format(digits: String, plus: Boolean): String {
        if (digits.isEmpty()) return ""
        val body = when {
            plus && digits.length > 10 -> {
                val cc = if (digits.startsWith("91")) 2 else minOf(3, digits.length - 7)
                digits.take(cc) + " " + groupTail(digits.drop(cc))
            }
            !plus && digits.length == 11 && digits.startsWith("0") ->
                digits.take(3) + " " + digits.substring(3, 7) + " " + digits.drop(7)
            !plus && digits.length == 10 ->
                digits.take(5) + " " + digits.drop(5)
            else -> groupTail(digits)
        }
        return if (plus) "+$body" else body
    }

    private fun groupTail(digits: String): String {
        if (digits.length <= 5) return digits
        val out = StringBuilder()
        var index = 0
        val first = digits.length % 5
        if (first > 0) {
            out.append(digits.take(first))
            index = first
        }
        while (index < digits.length) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(digits.substring(index, minOf(index + 5, digits.length)))
            index += 5
        }
        return out.toString()
    }
}

/**
 * Parses WhatsApp chat/call/message requests so the local grammar can handle
 * them offline. [Mode.APPEND] and [Mode.REPLACE_SEND] operate on the open chat
 * and therefore carry no contact.
 */
object WhatsAppCommand {

    enum class Action { OPEN_CHAT, VOICE_CALL, VIDEO_CALL, MESSAGE }
    enum class Mode { SEND, DRAFT, APPEND, APPEND_SEND, REPLACE_SEND }

    data class Request(
        val action: Action,
        val contact: String = "",
        val message: String = "",
        val mode: Mode = Mode.SEND
    )

    private val APPEND = Regex(
        "^(?:also\\s+add|add)\\s+(.+?)(?:\\s+to\\s+(?:that|the|this)\\s+message)?\\s*[.!]?$|" +
            "^(?:append|add\\s+this\\s+to\\s+(?:that|the)\\s+message)\\s*[:,-]?\\s*(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val REPLACE_SEND = Regex(
        "^(?:delete\\s+all\\s+and\\s+send|clear\\s+it\\s+and\\s+send|" +
            "clear\\s+the\\s+message\\s+and\\s+send|erase\\s+all\\s+and\\s+send|" +
            "delete\\s+everything\\s+and\\s+send)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_CHAT = Regex(
        "^(?:please\\s+)?open\\s+(?:the\\s+)?(?:whatsapp\\s+)?chat\\s+with\\s+(.+?)" +
            "(?:\\s+(?:on|in)\\s+whatsapp)?\\s*[.!]?$|" +
            "^(?:please\\s+)?open\\s+(.+?)(?:'s|\\s+)\\s+chat(?:\\s+(?:on|in)\\s+whatsapp)?\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val VIDEO_CALL = Regex(
        "^(?:please\\s+)?(?:start\\s+(?:a\\s+)?)?video\\s+call\\s+(?:to\\s+)?(.+?)" +
            "(?:\\s+(?:on|via|using|in)\\s+whatsapp)?\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:call|ring)\\s+(.+?)\\s+(?:on|via|using)\\s+whatsapp" +
            "\\s+(?:as\\s+a\\s+)?video\\s+call\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:make\\s+(?:a\\s+)?video\\s+call\\s+to|make\\s+(?:a\\s+)?video\\s+to|" +
            "whatsapp\\s+video\\s+call)\\s+(.+?)\\s+(?:on|via|using|in)\\s+whatsapp\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:make\\s+(?:a\\s+)?video\\s+call\\s+to|make\\s+(?:a\\s+)?video\\s+to|" +
            "whatsapp\\s+video\\s+call)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val VOICE_CALL = Regex(
        "^(?:please\\s+)?(?:voice|audio)\\s+call\\s+(?:to\\s+)?(.+?)" +
            "(?:\\s+(?:on|via|using|in)\\s+whatsapp)?\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:call|ring)\\s+(.+?)\\s+(?:on|via|using)\\s+whatsapp" +
            "(?:\\s+(?:as\\s+a\\s+)?(?:voice|audio)\\s+call)?\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:make\\s+(?:a\\s+)?(?:voice\\s+|audio\\s+)?call\\s+to|" +
            "whatsapp\\s+call)\\s+(.+?)\\s+(?:on|via|using|in)\\s+whatsapp\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:make\\s+(?:a\\s+)?(?:voice\\s+|audio\\s+)?call\\s+to|" +
            "whatsapp\\s+call)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val MESSAGE = Regex(
        "^(?:please\\s+)?send\\s+(?:a\\s+|the\\s+)?(?:whatsapp|wa)\\s+message\\s+to\\s+(.+?)" +
            "(?:\\s+(?:on|via|using)\\s+whatsapp)?\\s+(?:saying|that\\s+says|with\\s+the\\s+text)\\s+(.+?)\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:send\\s+(?:a\\s+)?message\\s+to|message|text)\\s+(.+?)" +
            "\\s+(?:on|via|using)\\s+whatsapp\\s+(?:saying|that\\s+says)?\\s*(.+?)\\s*[.!]?$|" +
            "^(?:please\\s+)?whatsapp\\s+(.+?)\\s+(?:saying|that\\s+says)\\s+(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val DRAFT = Regex(
        "^(?:please\\s+)?(?:type|draft)\\s+(.+?)\\s+(?:to|for)\\s+(.+?)" +
            "(?:\\s+(?:on|in)\\s+whatsapp)?\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val WHATSAPP_HINT = Regex("\\bwhatsapp\\b", RegexOption.IGNORE_CASE)

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        cleanAppend(text)?.let { return it }
        cleanReplace(text)?.let { return it }
        if (!WHATSAPP_HINT.containsMatchIn(text)) {
            // "open chat with Priya" means WhatsApp even without the app name.
            OPEN_CHAT.find(text)?.let { m ->
                val contact = cleanContact(m.groupValues[1].ifEmpty { m.groupValues[2] })
                if (contact.isNotBlank()) {
                    return Request(Action.OPEN_CHAT, contact = contact)
                }
            }
            return null
        }
        VIDEO_CALL.find(text)?.let { m ->
            val contact = cleanContact(firstCapture(m))
            if (contact.isNotBlank()) {
                return Request(Action.VIDEO_CALL, contact = contact)
            }
        }
        VOICE_CALL.find(text)?.let { m ->
            val contact = cleanContact(firstCapture(m))
            if (contact.isNotBlank()) {
                return Request(Action.VOICE_CALL, contact = contact)
            }
        }
        OPEN_CHAT.find(text)?.let { m ->
            val contact = cleanContact(m.groupValues[1].ifEmpty { m.groupValues[2] })
            if (contact.isNotBlank()) {
                return Request(Action.OPEN_CHAT, contact = contact)
            }
        }
        MESSAGE.find(text)?.let { m ->
            val contact = cleanContact(m.groupValues[1].ifEmpty { m.groupValues[3] })
            val message = (m.groupValues[2].ifEmpty { m.groupValues[4] }).trim()
            if (contact.isNotBlank() && message.isNotBlank()) {
                return Request(Action.MESSAGE, contact, message, Mode.SEND)
            }
        }
        DRAFT.find(text)?.let { m ->
            val message = m.groupValues[1].trim()
            val contact = cleanContact(m.groupValues[2])
            if (contact.isNotBlank() && message.isNotBlank()) {
                return Request(Action.MESSAGE, contact, message, Mode.DRAFT)
            }
        }
        return null
    }

    private fun cleanAppend(text: String): Request? {
        val match = APPEND.find(text) ?: return null
        var extra = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
        if (extra.isBlank()) return null
        val andSend = Regex("\\s+and\\s+send\\s*$", RegexOption.IGNORE_CASE)
            .containsMatchIn(extra)
        if (andSend) {
            extra = extra.replace(Regex("\\s+and\\s+send\\s*$", RegexOption.IGNORE_CASE), "")
        }
        return Request(
            Action.MESSAGE,
            message = extra.trim(),
            mode = if (andSend) Mode.APPEND_SEND else Mode.APPEND
        )
    }

    private fun cleanReplace(text: String): Request? {
        val match = REPLACE_SEND.find(text) ?: return null
        val message = match.groupValues[1].trim()
        if (message.isBlank()) return null
        return Request(Action.MESSAGE, message = message, mode = Mode.REPLACE_SEND)
    }

    /** The first non-empty capture group, for regexes with several phrasings. */
    private fun firstCapture(match: MatchResult): String {
        for (index in 1..match.groupValues.lastIndex) {
            val value = match.groupValues[index]
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun cleanContact(raw: String): String =
        raw.trim()
            .replace(Regex("^(?:the|my)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bsir\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', ',', '.', '"', '\'', '?', '!')
}

/**
 * Picks the exact name to type into WhatsApp's search box. A MyPeople alias
 * ("arun" -> "Arun") always resolves to the saved contact name before
 * anything else, so the raw alias is never searched.
 */
object WhatsAppContactRouting {
    fun searchQuery(
        spoken: String,
        entries: List<MyPeople.Entry>,
        fallbackName: String? = null
    ): String {
        val resolved = MyPeople.resolve(entries, spoken)?.contactName?.trim()
        if (!resolved.isNullOrEmpty()) return resolved
        val fallback = fallbackName?.trim().orEmpty()
        if (fallback.isNotEmpty()) return fallback
        return spoken.trim()
    }
}

/**
 * Camera voice commands. Voice Recorder requests never reach this parser, so
 * "record a voice note" keeps its existing flow.
 */
object CameraCommand {

    enum class Action { OPEN, OPEN_VIDEO, OPEN_PHOTO, FLIP_FRONT, FLIP_BACK, RECORD_BACK, RECORD_FRONT }

    data class Request(
        val action: Action,
        val mode: String? = null,
        val lens: String? = null
    )

    fun parse(raw: String?): Action? = parseRequest(raw)?.action

    fun parseRequest(raw: String?): Request? {
        val text = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (text.isEmpty()) return null
        if (Regex("\\bvoice\\s*(?:note|memo|recording)|\\baudio\\b").containsMatchIn(text)) {
            return null
        }
        val cameraWord = Regex("\\bcam(?:era)?\\b").containsMatchIn(text)
        val videoWord = Regex("\\bvideo\\b").containsMatchIn(text)
        if (!cameraWord && !videoWord) return null
        if (Regex("\\b(?:stop|pause|finish|end)\\b").containsMatchIn(text)) return null

        val front = Regex("\\bfront\\b|\\bselfie\\b|\\bface\\s+camera\\b")
            .containsMatchIn(text)
        val back = Regex("\\bback\\b|\\brear\\b").containsMatchIn(text)
        val videoMode = Regex(
            "\\bvideo\\s*(?:mode|tab)\\b|\\bin\\s+video\\b|\\bvideo\\s+camera\\b|\\bto\\s+video\\b"
        ).containsMatchIn(text)
        val photoMode = Regex(
            "\\bphoto\\s*(?:mode|tab)\\b|\\bin\\s+photo\\b|\\bstill\\s+(?:mode|image)\\b|\\bto\\s+photo\\b"
        ).containsMatchIn(text)
        val recordWord = Regex("\\b(?:record|recording|start\\s+recording|begin|capture)\\b")
            .containsMatchIn(text)
        val mode = when {
            videoMode -> "video"
            photoMode -> "photo"
            else -> null
        }

        if (recordWord) {
            return if (front) Request(Action.RECORD_FRONT, "video", "front")
            else Request(Action.RECORD_BACK, "video", "back")
        }
        val isCameraRequest = cameraWord || videoMode || photoMode
        if (!isCameraRequest) return null
        if (front) return Request(Action.FLIP_FRONT, mode, "front")
        if (back) return Request(Action.FLIP_BACK, mode, "back")
        return when (mode) {
            "video" -> Request(Action.OPEN_VIDEO, "video")
            "photo" -> Request(Action.OPEN_PHOTO, "photo")
            else -> Request(Action.OPEN)
        }
    }

    /**
     * Exact preparation steps for a camera+record request. Camera mode is
     * always selected and verified before any front-lens flip, and Record is
     * never auto-tapped: July silently pauses for the user to record manually.
     */
    fun preparationSteps(request: Request?): List<String> = when (request?.action) {
        Action.RECORD_FRONT -> listOf(
            "open_camera",
            "select_video_mode",
            "verify_video_mode",
            "flip_front",
            "verify_video_mode",
            "no_auto_record",
            "pause_silently"
        )
        Action.RECORD_BACK -> listOf(
            "open_camera",
            "select_video_mode",
            "verify_video_mode",
            "no_auto_record",
            "pause_silently"
        )
        else -> emptyList()
    }
}

/**
 * Gallery → Albums → Photos priority. OEM galleries win over Google Photos,
 * except when the user explicitly says "Google Photos".
 */
object GalleryPriority {

    val GALLERY_PACKAGES = setOf(
        "com.sec.android.gallery3d",
        "com.miui.gallery",
        "com.coloros.gallery3d",
        "com.vivo.gallery",
        "com.oneplus.gallery",
        "com.android.gallery3d"
    )

    private val PHOTOS_PACKAGE = "com.google.android.apps.photos"

    private fun normalized(text: String): String =
        text.lowercase(Locale.US).replace(Regex("[^a-z0-9 ]"), " ").trim()

    fun isGalleryRequest(raw: String?): Boolean {
        val query = normalized(
            raw.orEmpty().replace(
                Regex(
                    "^(?:(?:open|launch|show|start|go\\s+to)\\s+)?(?:(?:the|my)\\s+)?",
                    RegexOption.IGNORE_CASE
                ),
                ""
            )
        )
        return query in setOf("gallery", "photos", "albums", "google photos", "photo gallery",
            "gallery app", "photos app", "albums app")
    }

    fun rank(app: PackageResolver.Launchable): Int = when {
        app.packageName in GALLERY_PACKAGES -> 0
        normalized(app.label) == "gallery" || normalized(app.label).startsWith("gallery ") -> 0
        normalized(app.label) == "albums" || normalized(app.label).startsWith("albums ") -> 1
        app.packageName == PHOTOS_PACKAGE -> 2
        normalized(app.label) == "photos" || normalized(app.label).startsWith("photos ") -> 2
        else -> Int.MAX_VALUE
    }

    fun pick(
        raw: String?,
        apps: List<PackageResolver.Launchable>
    ): PackageResolver.Launchable? {
        val query = normalized(raw.orEmpty())
        val candidates = apps.filter { rank(it) != Int.MAX_VALUE }
        if (candidates.isEmpty()) return null
        if (query.contains("google photos")) {
            return candidates.firstOrNull {
                it.packageName == PHOTOS_PACKAGE || normalized(it.label) == "photos"
            }
        }
        val wanted = when {
            query.contains("albums") -> setOf(0, 1)
            else -> setOf(0, 1, 2)
        }
        return candidates
            .filter { rank(it) in wanted }
            .sortedWith(compareBy<PackageResolver.Launchable> { rank(it) }.thenBy { it.label })
            .firstOrNull()
    }
}

/** "open <channel> in YouTube" vs. "play <video> on YouTube". */
object YouTubeChannelCommand {

    private val REQUEST = Regex(
        "^(?:please\\s+)?(?:open|go\\s+to|show(?:\\s+me)?|take\\s+me\\s+to)\\s+(.+?)" +
            "(?:\\s+channel)?\\s+(?:in|on)\\s+youtube\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /**
     * "go to <channel> and play the latest/recent/newest video [from X]",
     * with or without "on/in YouTube".
     */
    private val CHANNEL_THEN_RECENT = Regex(
        "^(?:please\\s+)?(?:open|go\\s+to|show(?:\\s+me)?|take\\s+me\\s+to)\\s+(.+?)" +
            "(?:\\s+channel)?(?:\\s+(?:in|on)\\s+youtube)?" +
            "\\s+and(?:\\s+then)?\\s+(?:play|watch|open|start)\\s+(?:the\\s+)?(?:most\\s+)?" +
            "(?:recent|latest|newest|last|new)\\s+video" +
            "(?:\\s+(?:from|of|on|in|by)\\s+(.+?))?\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** "go to <channel> channel" without naming YouTube. */
    private val CHANNEL_SUFFIX_REQUEST = Regex(
        "^(?:please\\s+)?(?:open|go\\s+to|show(?:\\s+me)?|take\\s+me\\s+to)\\s+(.+?)\\s+channel\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /** "play the recent video from VJ Siddhu Vlogs" / "play latest video of X". */
    private val RECENT = Regex(
        "^(?:please\\s+)?(?:play|watch|open)\\s+(?:the\\s+)?(?:most\\s+)?" +
            "(?:recent|latest|newest|last)\\s+video\\s+(?:from|of|on|by)\\s+(.+?)" +
            "(?:\\s+(?:on|in)\\s+youtube)?\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:play|watch|open)\\s+(?:the\\s+)?(.+?)'?s?\\s+" +
            "(?:recent|latest|newest|last)\\s+video(?:\\s+(?:on|in)\\s+youtube)?\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    private val NOT_A_CHANNEL = setOf(
        "the", "my", "a", "an", "this", "that", "video", "latest", "recent", "newest"
    )

    fun parse(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (Regex("^\\s*(?:play|watch)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return null
        }
        val match = REQUEST.find(text) ?: CHANNEL_SUFFIX_REQUEST.find(text) ?: return null
        val channel = match.groupValues[1]
            .trim()
            .replace(Regex("^(?:the|my)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+channel$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', ',', '.', '"', '\'', '?', '!')
        return channel.takeIf { it.isNotBlank() && it.length <= 60 }
    }

    /** Channel name from "play the recent video from <channel>". */
    fun parseRecent(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val compound = CHANNEL_THEN_RECENT.find(text)
        val match = RECENT.find(text)
        val rawChannel = when {
            compound != null -> compound.groupValues[1]
            match != null -> match.groupValues[1].ifEmpty { match.groupValues[2] }
            else -> return null
        }
        val channel = rawChannel
            .trim()
            .replace(Regex("^(?:the|my)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+channel$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', ',', '.', '"', '\'', '?', '!')
        if (channel.lowercase(Locale.US) in NOT_A_CHANNEL) return null
        return channel.takeIf { it.isNotBlank() && it.length <= 60 }
    }
}

/**
 * Parses requests to ask an AI app (ChatGPT, Gemini, Claude) a question.
 * The query stays in the app; July only types and submits it.
 */
object AiAppCommand {

    data class Request(
        val appName: String,
        val query: String,
        val newChat: Boolean = false,
        val readAnswer: Boolean = false,
        /** Bare "open a new chat and search X": resolve the active AI app. */
        val foregroundAi: Boolean = false
    )

    private val APPS = mapOf(
        "chatgpt" to "ChatGPT",
        "chat gpt" to "ChatGPT",
        "gpt" to "ChatGPT",
        "gemini" to "Gemini",
        "google bard" to "Gemini",
        "bard" to "Gemini",
        "claude" to "Claude",
        "perplexity" to "Perplexity",
        "copilot" to "Copilot",
        "deepseek" to "DeepSeek"
    )

    private val APP = "(chatgpt|chat\\s*gpt|gpt|gemini|google\\s+bard|bard|claude|" +
        "perplexity|copilot|deepseek)"
    private val ASK = "(?:search|ask|find|look\\s+up|query|prompt|type)"
    private val OPEN_ASK = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?$APP\\s+" +
            "(?:and\\s+)?(?:start\\s+(?:a\\s+)?new\\s+chat\\s+(?:and\\s+)?)?$ASK\\s+(.+?)\\s*[.!]?$|" +
            "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?$APP\\s+" +
            "(?:and\\s+)?(?:start\\s+(?:a\\s+)?new\\s+chat)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val IN_APP = Regex(
        "^(?:please\\s+)?$ASK\\s+(.+?)\\s+(?:in|on|with|using)\\s+" +
            "(?:the\\s+)?$APP\\s*[.!]?$|" +
            "^(?:please\\s+)?$ASK\\s+(?:the\\s+)?$APP\\s+(?:to\\s+|for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val NEW_CHAT = Regex("\\b(?:new|fresh|another)\\s+chat\\b", RegexOption.IGNORE_CASE)

    // ChatGPT-only new-chat phrasings that put "new chat" before the app:
    // "open new chat in chatgpt and find X", "start a new chat in chatgpt
    // and ask X", "new chat in chatgpt X". Gemini/Claude parsing is untouched.
    private const val CHATGPT_APP = "(?:chatgpt|chat\\s*gpt|gpt)"
    private const val NEW_CHAT_WORD = "(?:new|fresh|another)"
    private val CHATGPT_NEW_CHAT_VERB = Regex(
        "^(?:please\\s+)?(?:open|start|begin|create|make|launch)\\s+" +
            "(?:a\\s+|the\\s+)?$NEW_CHAT_WORD\\s+chat\\s+" +
            "(?:(?:in|on|with|inside)\\s+)?$CHATGPT_APP" +
            "\\s+(?:and\\s+)?(?:$ASK\\s+)?(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val CHATGPT_NEW_CHAT_BARE = Regex(
        "^(?:please\\s+)?(?:a\\s+)?$NEW_CHAT_WORD\\s+chat\\s+" +
            "(?:in|on|with|inside)\\s+$CHATGPT_APP" +
            "\\s+(?:and\\s+)?(?:$ASK\\s+)?(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val CHATGPT_OPEN_AND_NEW_CHAT = Regex(
        "^(?:please\\s+)?(?:open|launch|start|go\\s+to)\\s+$CHATGPT_APP\\s+(?:and\\s+)?" +
            "(?:start|open|create|begin)\\s+(?:a\\s+|the\\s+)?$NEW_CHAT_WORD\\s+chat" +
            "\\s*(?:and\\s+)?(?:$ASK\\s+)?(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    // Gemini new-chat phrasings. ChatGPT/Claude parsing above/below stays intact.
    private const val GEMINI_APP_WORD = "(?:gemini|google\\s+bard|bard)"
    private const val NEW_CHAT_ASK =
        "(?:search|find|ask|explain|tell\\s+me|look\\s+up|lookup)"
    private val GEMINI_NEW_CHAT_VERB = Regex(
        "^(?:please\\s+)?(?:open|start|begin|create|make|launch)\\s+" +
            "(?:a\\s+|the\\s+)?$NEW_CHAT_WORD\\s+chat\\s+" +
            "(?:(?:in|on|with|inside)\\s+)?$GEMINI_APP_WORD\\s+(?:and\\s+)?$NEW_CHAT_ASK\\s+" +
            "(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    private val GEMINI_NEW_CHAT_BARE = Regex(
        "^(?:please\\s+)?(?:a\\s+)?$NEW_CHAT_WORD\\s+chat\\s+" +
            "(?:in|on|with|inside)\\s+$GEMINI_APP_WORD\\s+" +
            "(?:(?:and\\s+)?$NEW_CHAT_ASK\\s+)?(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )
    // Bare "open a new chat and search X" routes to the active AI app (Gemini
    // when none is foreground), never to Google/Chrome web search.
    private val BARE_NEW_CHAT_VERB = Regex(
        "^(?:please\\s+)?(?:open|start|begin|create|make|launch)\\s+" +
            "(?:a\\s+|the\\s+)?$NEW_CHAT_WORD\\s+chat\\s+and\\s+$NEW_CHAT_ASK\\s+" +
            "(?:for\\s+|about\\s+)?(.+?)\\s*[.!]?$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Whether an AI request must start a new chat. An explicit new_chat flag
     * wins; otherwise only an explicit "new/fresh/another chat" phrase in the
     * query turns it on. The default is to continue the active chat.
     */
    fun newChatRequested(explicit: Boolean, query: String?): Boolean =
        explicit || (!query.isNullOrBlank() && NEW_CHAT.containsMatchIn(query))

    private val LEADING_FOR = Regex("^for\\s+", RegexOption.IGNORE_CASE)
    private val READ_ALOUD = Regex(
        "\\b(?:read\\s+(?:it|this|that|the\\s+answer|the\\s+response)|" +
            "tell\\s+me\\s+what\\s+(?:it|that)\\s+says|" +
            "read\\s+(?:it\\s+)?out\\s+loud)\\b",
        RegexOption.IGNORE_CASE
    )

    private fun cleanQuery(raw: String, newChat: Boolean): String {
        var query = raw.trim()
        if (newChat) query = query.replace(NEW_CHAT, "")
        query = query.trim(' ', ',', '.')
        // "search for what is ..." -> the query itself starts at "what is ...".
        query = query.replace(LEADING_FOR, "").trim(' ', ',', '.')
        return query
    }

    fun parse(raw: String?): Request? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val newChat = NEW_CHAT.containsMatchIn(text)
        val readAnswer = READ_ALOUD.containsMatchIn(text)
        (CHATGPT_NEW_CHAT_VERB.find(text)
            ?: CHATGPT_NEW_CHAT_BARE.find(text)
            ?: CHATGPT_OPEN_AND_NEW_CHAT.find(text))?.let { match ->
            val query = cleanQuery(match.groupValues[1], newChat = true)
            if (query.isNotBlank()) {
                return Request("ChatGPT", query, newChat = true, readAnswer = readAnswer)
            }
        }
        (GEMINI_NEW_CHAT_VERB.find(text) ?: GEMINI_NEW_CHAT_BARE.find(text))?.let { match ->
            val query = cleanQuery(match.groupValues[1], newChat = true)
            if (query.isNotBlank()) {
                return Request("Gemini", query, newChat = true, readAnswer = readAnswer)
            }
        }
        BARE_NEW_CHAT_VERB.find(text)?.let { match ->
            val query = cleanQuery(match.groupValues[1], newChat = true)
            if (query.isNotBlank()) {
                return Request(
                    "Gemini",
                    query,
                    newChat = true,
                    readAnswer = readAnswer,
                    foregroundAi = true
                )
            }
        }
        OPEN_ASK.find(text)?.let { match ->
            val app = appName(match.groupValues[1])
            val query = cleanQuery(match.groupValues[2], newChat)
            // A bare "open ChatGPT and start a new chat" carries no query.
            return Request(
                app,
                query,
                newChat = newChat || query.isEmpty(),
                readAnswer = readAnswer
            )
        }
        IN_APP.find(text)?.let { match ->
            // Alternative 1: "search <query> in <app>"  -> groups 1,2
            // Alternative 2: "ask <app> <query>"        -> groups 3,4
            val inAppQuery = match.groupValues[1].trim()
            val inAppApp = match.groupValues[2].trim()
            val askApp = match.groupValues[3].trim()
            val askQuery = match.groupValues[4].trim()
            val (appRaw, rawQuery) = when {
                inAppApp.isNotBlank() -> inAppApp to inAppQuery
                askApp.isNotBlank() -> askApp to askQuery
                else -> return null
            }
            val query = cleanQuery(rawQuery, newChat)
            if (query.isBlank()) return null
            return Request(appName(appRaw), query, newChat, readAnswer)
        }
        return null
    }

    private fun appName(raw: String): String {
        val key = raw.lowercase().replace(Regex("\\s+"), " ").trim()
        return APPS[key] ?: raw.trim().replaceFirstChar { it.uppercase() }
    }
}

/**
 * Turns "1st", "first one", "second", "2nd one" or "number 1" into a
 * zero-based list index, so a disambiguation prompt can be answered by
 * position as well as by name. Returns -1 when no ordinal is present.
 */
object OrdinalChoice {

    private val ORDINALS = mapOf(
        "first" to 0, "1st" to 0,
        "second" to 1, "2nd" to 1,
        "third" to 2, "3rd" to 2,
        "fourth" to 3, "4th" to 3,
        "fifth" to 4, "5th" to 4
    )

    private val NUMBERS = mapOf(
        "one" to 0, "1" to 0,
        "two" to 1, "2" to 1,
        "three" to 2, "3" to 2,
        "four" to 3, "4" to 3,
        "five" to 4, "5" to 4
    )

    fun index(spoken: String): Int {
        val words = spoken.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return -1
        // Explicit ordinals win: "first one" is index 0, never the bare "one".
        for (word in words) ORDINALS[word]?.let { return it }
        // "number 1", "number two"
        val numberAt = words.indexOf("number")
        if (numberAt >= 0) {
            words.getOrNull(numberAt + 1)?.let { next -> NUMBERS[next]?.let { return it } }
        }
        // A bare number word, e.g. "the second" already handled; "the one".
        for (word in words) NUMBERS[word]?.let { return it }
        return -1
    }
}

/** One spoken disambiguation line for unnamed playlist requests. */
object PlaylistPrompt {

    const val MAX = 5

    fun candidates(all: List<String>): List<String> =
        all.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase(Locale.US) }
            .take(MAX)

    fun sentence(all: List<String>): String {
        val names = candidates(all)
        if (names.isEmpty()) return "I couldn't find any playlists, sir."
        val joined = when (names.size) {
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> names.dropLast(1).joinToString(", ") + ", and " + names.last()
        }
        return "Which playlist should I play, sir? I see $joined."
    }
}
