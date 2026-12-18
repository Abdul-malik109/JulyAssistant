package com.july.assistant

/**
 * Pure text helpers for matching spoken names against saved contact names.
 *
 * Speech recognition rarely returns the exact spelling of a saved contact
 * ("sudharson" vs "Sudhar-son", "Krishna SRM" vs "krishna s r m"), and Indian
 * names in particular vary by one or two letters. Everything here is plain
 * Kotlin so it can be unit-tested without Android.
 */
object Names {

    /** Lowercase, strip accents and every non-alphanumeric character. */
    fun normalize(value: String): String {
        val folded = java.text.Normalizer.normalize(value.lowercase(), java.text.Normalizer.Form.NFD)
        return folded
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), "")
    }

    private fun tokens(value: String): List<String> =
        value.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .map { normalize(it) }
            .filter { it.isNotEmpty() }

    /** 1.0 for identical strings, 0.0 for completely different ones. */
    fun similarity(a: String, b: String): Double {
        val x = normalize(a)
        val y = normalize(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val max = maxOf(x.length, y.length)
        // Cheap reject: even a perfect alignment cannot clear the threshold.
        if (Math.abs(x.length - y.length) > 4) return 0.0
        return 1.0 - levenshtein(x, y).toDouble() / max
    }

    /**
     * Consonant skeleton used for Indian-English phonetic matching.
     *
     * Speech recognition frequently drops or reshapes vowels and aspirated
     * consonants: "Krishna" becomes "kissah" or "krishnah", "Bharath" becomes
     * "barat". Mapping the common Indian transliteration pairs and keeping only
     * consonants makes those variants collide without turning every name into
     * the same key. Examples: Krishna -> krshn, kissah -> ksh.
     */
    fun phoneticKey(value: String): String {
        var s = normalize(value)
        if (s.isEmpty()) return ""
        s = s
            .replace("ph", "f")
            .replace("bh", "b")
            .replace("dh", "d")
            .replace("th", "t")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("ch", "c")
            .replace("sh", "s")
            .replace("ck", "k")
            .replace("q", "k")
            .replace("x", "ks")
            .replace("z", "s")
            .replace("w", "v")
            .replace("y", "i")
            // Remaining standalone "h" is usually noise from speech
            // recognition ("kissah" for "Krishna").
            .replace("h", "")
        val consonants = s.filter { it !in "aeiou" }
        val key = if (consonants.isEmpty()) s.take(1) else consonants
        return key.replace(Regex("(.)\\1+"), "$1")
    }

    /**
     * Phonetic agreement between two names. A short speech variant often has a
     * consonant skeleton that is a subsequence of the saved name ("ksh" inside
     * "krshn"), which normal edit distance alone cannot see.
     */
    fun phoneticSimilarity(a: String, b: String): Double {
        val x = phoneticKey(a)
        val y = phoneticKey(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val shortest = minOf(x.length, y.length)
        val longest = maxOf(x.length, y.length)
        if (shortest < 2) return 0.0
        // A consonant skeleton must cover a real share of the name. Otherwise
        // a short unrelated key hides inside a longer one ("ansari" -> nsr is
        // only 3/7 of "krishna srm" -> krsnsrm, so it must not match).
        if (shortest.toDouble() / longest < 0.5) return 0.0
        if (x.contains(y) || y.contains(x)) return 0.88
        if (isSubsequence(x, y) || isSubsequence(y, x)) return 0.80
        val max = maxOf(x.length, y.length)
        val sim = 1.0 - levenshtein(x, y).toDouble() / max
        return if (sim >= 0.78) sim * 0.9 else 0.0
    }

    private fun isSubsequence(needle: String, haystack: String): Boolean {
        if (needle.isEmpty()) return true
        var i = 0
        for (c in haystack) {
            if (c == needle[i]) {
                i++
                if (i == needle.length) return true
            }
        }
        return false
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val swap = prev
            prev = cur
            cur = swap
        }
        return prev[b.length]
    }

    /**
     * How confident we are that [name] is what the user said as [spoken].
     * 1.0 exact, 0.93 prefix, 0.86 substring, then fuzzy edit distance.
     * Returns 0.0 below the "worth showing" threshold.
     */
    fun score(name: String, spoken: String): Double {
        val n = normalize(name)
        val q = normalize(spoken)
        if (n.isEmpty() || q.isEmpty()) return 0.0
        if (n == q) return 1.0
        if (n.startsWith(q)) return 0.93
        if (n.contains(q)) return 0.86
        if (q.length >= 4 && q.contains(n)) return 0.80

        // Very short words ("sai", "ravi") must match on prefix/contains only,
        // otherwise fuzzy matching invents friends.
        if (q.length < 3) return 0.0

        var best = similarity(n, q)
        // Phonetic matching catches STT variants such as "kissah" for
        // "Krishna" where edit distance alone falls below the cut-off.
        val phonetic = phoneticSimilarity(n, q)
        if (phonetic > 0) best = maxOf(best, phonetic)
        if (q.length >= 4) {
            val spokenTokens = tokens(spoken)
            // Only tokens with real letters count. A contact literally named
            // "T" or "EB" must not match every long word just because it has
            // no meaningful token of its own.
            val meaningful = tokens(name).filter { it.length >= 3 }
            if (meaningful.isNotEmpty()) {
                val matched = meaningful.count { nt ->
                    spokenTokens.any { st -> st.length >= 3 && (st == nt || similarity(nt, st) >= 0.85) }
                }
                if (matched > 0) {
                    val coverage = matched.toDouble() / meaningful.size
                    best = maxOf(best, 0.70 + 0.20 * coverage)
                }
            }
        }
        return if (best >= 0.75) best else 0.0
    }

    /** Shared cutoff so chat and dialling agree on what counts as "a match". */
    const val MATCH_THRESHOLD = 0.75
}
