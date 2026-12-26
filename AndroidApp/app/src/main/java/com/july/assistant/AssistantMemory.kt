package com.july.assistant

import java.util.Locale

/**
 * Pure Kotlin 3-tier memory coordinator (JVM-testable without Android Context).
 *
 * Tier 1: Last [maxRawTurns] raw turns in RAM (default 5, keeping 4–6 turns).
 * Tier 2: Rolling 3–5 bullet summary of evicted turns.
 * Tier 3: Pluggable persistent fact retriever (backed by SQLite FTS in
 *         [MemoryStore]) returning only the top 2–3 matching facts per prompt.
 */
interface FactRetriever {
    fun search(query: String, limit: Int = 3): List<String>
    fun save(fact: String) {}
}

class MemoryBuffer(
    val maxRawTurns: Int = 5,
    val maxBullets: Int = 5,
    private val factRetriever: FactRetriever? = null
) {
    init {
        require(maxRawTurns in 4..6) { "maxRawTurns should be in 4..6" }
        require(maxBullets in 3..5) { "maxBullets should be in 3..5" }
    }

    private val rawTurns = ArrayDeque<BrainTurn>()
    private val summaryBullets = ArrayDeque<String>()

    @Synchronized
    fun recordTurn(userText: String, assistantText: String) {
        val u = userText.trim().take(400)
        val a = assistantText.trim().take(400)
        if (u.isEmpty() && a.isEmpty()) return
        if (u.isNotEmpty()) rawTurns.addLast(BrainTurn("user", u))
        if (a.isNotEmpty()) rawTurns.addLast(BrainTurn("assistant", a))
        trimAndSummarize()
    }

    @Synchronized
    fun recentTurns(): List<BrainTurn> = rawTurns.toList()

    @Synchronized
    fun rollingBullets(): List<String> = summaryBullets.toList()

    @Synchronized
    fun clear() {
        rawTurns.clear()
        summaryBullets.clear()
    }

    /**
     * Compact prompt block containing the rolling 3–5 bullet summary (Tier 2)
     * plus only the top 2–3 matching persistent facts (Tier 3).
     */
    @Synchronized
    fun buildContextBlock(query: String, maxFacts: Int = 3): String {
        val parts = mutableListOf<String>()
        if (summaryBullets.isNotEmpty()) {
            parts.add(
                "Earlier summary:\n" + summaryBullets.joinToString("\n") { "- $it" }
            )
        }
        val facts = factRetriever?.search(query, maxFacts.coerceIn(1, 3)).orEmpty()
        if (facts.isNotEmpty()) {
            parts.add(
                "Relevant saved facts:\n" + facts.take(3).joinToString("\n") { "- $it" }
            )
        }
        return parts.joinToString("\n\n")
    }

    private fun trimAndSummarize() {
        val maxMessages = maxRawTurns * 2
        while (rawTurns.size > maxMessages) {
            val evicted = rawTurns.removeFirst()
            val bullet = condense(evicted)
            if (bullet.isNotEmpty()) {
                // Keep bullets deduplicated and capped at maxBullets (3–5).
                if (summaryBullets.none { it.equals(bullet, ignoreCase = true) }) {
                    summaryBullets.addLast(bullet)
                    while (summaryBullets.size > maxBullets) summaryBullets.removeFirst()
                }
            }
        }
    }

    private fun condense(turn: BrainTurn): String {
        val text = turn.content.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return ""
        val prefix = if (turn.role == "user") "User" else "July"
        val short = if (text.length > 90) text.take(87).trimEnd() + "..." else text
        return "$prefix: $short"
    }
}

/**
 * Simple in-memory keyword ranker useful for tests and fallback when SQLite
 * has not been initialised yet.
 */
class InMemoryFactStore(initial: List<String> = emptyList()) : FactRetriever {
    private val facts = initial.toMutableList()

    override fun save(fact: String) {
        val clean = fact.trim()
        if (clean.isEmpty()) return
        if (facts.none { it.equals(clean, ignoreCase = true) }) {
            facts.add(clean)
        }
    }

    override fun search(query: String, limit: Int): List<String> {
        val tokens = query.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
            .toSet()
        if (tokens.isEmpty()) return emptyList()
        return facts
            .map { fact ->
                val fTokens = fact.lowercase(Locale.US)
                    .split(Regex("[^a-z0-9]+"))
                    .toSet()
                val score = tokens.count { it in fTokens }
                fact to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit.coerceIn(1, 3))
            .map { it.first }
    }
}

/** Process-wide 3-tier memory singleton used by [Brain] and services. */
object AssistantMemory {
    @Volatile
    private var retriever: FactRetriever? = null

    @Volatile
    var buffer: MemoryBuffer = MemoryBuffer(maxRawTurns = 5, maxBullets = 5)
        private set

    fun attachStore(store: FactRetriever) {
        retriever = store
        buffer = MemoryBuffer(maxRawTurns = 5, maxBullets = 5, factRetriever = store)
    }

    fun recordTurn(userText: String, assistantText: String) {
        buffer.recordTurn(userText, assistantText)
    }

    fun rememberFact(fact: String) {
        retriever?.save(fact)
    }

    fun buildContextBlock(query: String): String = buffer.buildContextBlock(query, maxFacts = 3)

    fun clear() = buffer.clear()
}
