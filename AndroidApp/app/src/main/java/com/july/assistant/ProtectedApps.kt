package com.july.assistant

import android.content.Context
import android.util.Log

/**
 * Extra "never touch" packages, loaded from `assets/protected_packages.txt`.
 *
 * ActionPolicy keeps a built-in baseline so the policy stays pure Kotlin and
 * unit-testable without a Context. This loader only *adds* entries; it can
 * never make a package less protected.
 */
object ProtectedApps {
    private const val TAG = "ProtectedApps"
    private const val ASSET = "protected_packages.txt"

    /** Exact package names. */
    @Volatile
    private var exact: Set<String> = emptySet()

    /** Prefixes that must match from the start of the package name. */
    @Volatile
    private var prefixes: List<String> = emptyList()

    fun load(context: Context) {
        val text = runCatching {
            context.applicationContext.assets.open(ASSET).bufferedReader().use { it.readText() }
        }.getOrElse {
            Log.w(TAG, "Could not read $ASSET", it)
            ""
        }
        val parsed = parse(text)
        exact = parsed.first
        prefixes = parsed.second
        Log.d(TAG, "Loaded ${exact.size} exact and ${prefixes.size} prefix rules")
    }

    /**
     * Pure parser so it can be unit-tested. Accepts `#` comments, blank lines,
     * exact package names, and `prefix.*` prefix rules.
     */
    fun parse(text: String): Pair<Set<String>, List<String>> {
        val exact = linkedSetOf<String>()
        val prefixes = linkedSetOf<String>()
        text.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            when {
                line.endsWith(".*") -> {
                    val p = line.removeSuffix("*").removeSuffix(".")
                    if (p.isNotEmpty()) prefixes.add(p)
                }
                else -> exact.add(line)
            }
        }
        return exact to prefixes.toList()
    }

    fun isProtected(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        if (p in exact) return true
        return prefixes.any { p.startsWith(it) }
    }

    fun count(): Int = exact.size + prefixes.size
}
