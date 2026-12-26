package com.july.assistant

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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

    /** User-added app exclusions (banking/password apps blocked from capture/vision). */
    @Volatile
    private var userExcluded: Set<String> = emptySet()

    fun setUserExcluded(packages: Collection<String>) {
        userExcluded = packages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun addUserExcluded(pkg: String) {
        val clean = pkg.trim().lowercase()
        if (clean.isEmpty()) return
        userExcluded = userExcluded + clean
    }

    fun removeUserExcluded(pkg: String) {
        val clean = pkg.trim().lowercase()
        if (clean.isEmpty()) return
        userExcluded = userExcluded - clean
    }

    fun getUserExcluded(): Set<String> = userExcluded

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
        if (p in userExcluded) return true
        if (p in exact) return true
        return prefixes.any { p.startsWith(it) }
    }

    fun count(): Int = exact.size + prefixes.size + userExcluded.size

    // ---------------------------------------------------------------- drift check

    /** A finance-looking app that is not in the protected list yet. */
    data class FinanceApp(val label: String, val packageName: String)

    // Deliberately broad: a false suggestion is only a warning in the UI, while
    // a missed bank app means July could interact with it.
    private val FINANCE_WORDS = listOf(
        "bank", "banking", "pay", "payment", "wallet", "upi", "finance",
        "financial", "loan", "lending", "credit", "insurance", "insure",
        "invest", "investment", "trading", "broker", "broking", "mutual fund",
        "mutual", "sip", "crypto", "bitcoin", "money", "cash", "fintech",
        "nbfc", "chit fund", "gold loan", "prepaid", "remit", "forex",
        "securities", "demat", "pension", "tax"
    )

    // Well-known apps whose display name contains none of the words above.
    private val FINANCE_BRANDS = listOf(
        "slice", "jupiter", "navi", "kreditbee", "monee", "fampay",
        "junio", "supermoney", "jar", "fold", "kiwi", "onecard", "uni",
        "payzapp", "bharatpe", "mobikwik", "freecharge"
    )

    /** Pure name test, so the suggestion list can be unit-tested. */
    fun looksFinancial(label: String): Boolean {
        val n = label.lowercase().trim()
        if (n.isEmpty()) return false
        return FINANCE_WORDS.any { n.contains(it) } ||
            FINANCE_BRANDS.any { n == it || n.startsWith("$it ") || n.contains(" $it") }
    }

    /**
     * Lists installed user apps that look financial but are not already
     * covered by the built-in or asset list. Called off the main thread.
     */
    fun scanUnknownFinance(context: Context): List<FinanceApp> {
        val pm = context.packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())
        val out = mutableListOf<FinanceApp>()
        for (info in apps) {
            if (info.packageName == context.packageName) continue
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem) continue
            if (isProtected(info.packageName) || ActionPolicy.isSensitivePackage(info.packageName)) {
                continue
            }
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault("")
            if (label.isBlank() || !looksFinancial(label)) continue
            out.add(FinanceApp(label, info.packageName))
        }
        return out.sortedBy { it.label.lowercase() }
    }
}
