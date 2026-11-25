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
        if (q.length >= 4) {
            val nameTokens = tokens(name)
            val spokenTokens = tokens(spoken)
            if (nameTokens.isNotEmpty()) {
                var matched = 0
                for (nt in nameTokens) {
                    if (nt.length < 3) {
                        matched++ // ignore tiny particles such as "of"
                        continue
                    }
                    val hit = spokenTokens.any { st ->
                        st.length >= 3 && (st == nt || similarity(nt, st) >= 0.85)
                    }
                    if (hit) matched++
                }
                // A shared first name alone is weak evidence ("Krishna" vs
                // "Krishna Home"). Scale by how much of the saved name matched.
                val coverage = matched.toDouble() / nameTokens.size
                if (matched > 0) best = maxOf(best, 0.70 + 0.20 * coverage)
            }
        }
        return if (best >= 0.75) best else 0.0
    }

    /** Shared cutoff so chat and dialling agree on what counts as "a match". */
    const val MATCH_THRESHOLD = 0.75
}
