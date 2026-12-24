package com.friday.assistant.nlu

import android.content.Context
import android.content.Intent
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Indexed launcher application entry with normalized name and common aliases.
 */
data class AppEntry(
    val packageName: String,
    val label: String,
    val normalized: String,
    val aliases: Set<String>
)

sealed class AppMatchResult {
    data class Confident(val entry: AppEntry, val score: Float) : AppMatchResult()
    data class Ambiguous(val candidates: List<AppEntry>, val topScore: Float) : AppMatchResult()
    data class NotFound(val query: String) : AppMatchResult()
}

/**
 * Dynamic device application catalog built from Launcher activities.
 * Resolves user app queries using exact/alias, prefix, Jaro-Winkler, and Levenshtein scoring.
 */
class AppCatalogIndex(private val context: Context) {

    companion object {
        const val OPEN_THRESHOLD = 0.72f
        const val SUGGEST_THRESHOLD = 0.55f
        private const val AMBIGUITY_MARGIN = 0.08f

        private val KNOWN_ALIASES: Map<String, Set<String>> = mapOf(
            "youtube" to setOf("yt", "youtube"),
            "whatsapp" to setOf("wa", "whatsapp", "whats app"),
            "instagram" to setOf("insta", "ig", "instagram"),
            "calculator" to setOf("calc", "calculator"),
            "camera" to setOf("cam", "camera"),
            "chrome" to setOf("chrome", "google chrome"),
            "brave" to setOf("brave", "brave browser"),
            "clock" to setOf("clock", "alarm", "timer"),
            "settings" to setOf("settings", "setting", "system settings"),
            "maps" to setOf("maps", "google maps")
        )
    }

    @Volatile
    private var entries: List<AppEntry> = emptyList()

    fun refresh() {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = pm.queryIntentActivities(intent, 0)

        val seenPackages = HashSet<String>()
        val catalog = ArrayList<AppEntry>(resolveInfos.size)

        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seenPackages.add(pkg)) continue

            val rawLabel = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (rawLabel.isEmpty()) continue

            val norm = normalize(rawLabel)
            if (norm.isEmpty()) continue

            val aliases = LinkedHashSet<String>()
            aliases.add(norm)
            for ((key, aliasSet) in KNOWN_ALIASES) {
                if (norm == key || norm.contains(key)) {
                    aliases.addAll(aliasSet)
                }
            }

            catalog.add(
                AppEntry(
                    packageName = pkg,
                    label = rawLabel,
                    normalized = norm,
                    aliases = aliases
                )
            )
        }

        entries = catalog
    }

    fun resolve(rawQuery: String): AppMatchResult {
        if (entries.isEmpty()) {
            refresh()
        }

        val query = normalize(rawQuery)
        if (query.isEmpty()) {
            return AppMatchResult.NotFound(rawQuery)
        }

        data class ScoredEntry(val entry: AppEntry, val score: Float)

        val scored = ArrayList<ScoredEntry>(entries.size)
        for (entry in entries) {
            val score = scoreEntry(query, entry)
            if (score >= SUGGEST_THRESHOLD) {
                scored.add(ScoredEntry(entry, score))
            }
        }

        if (scored.isEmpty()) {
            return AppMatchResult.NotFound(rawQuery)
        }

        scored.sortByDescending { it.score }
        val top = scored[0]

        if (top.score >= OPEN_THRESHOLD) {
            if (scored.size > 1) {
                val second = scored[1]
                if (second.score >= OPEN_THRESHOLD && (top.score - second.score) < AMBIGUITY_MARGIN) {
                    val ambiguousList = scored
                        .filter { it.score >= OPEN_THRESHOLD && (top.score - it.score) < AMBIGUITY_MARGIN }
                        .map { it.entry }
                    return AppMatchResult.Ambiguous(ambiguousList, top.score)
                }
            }
            return AppMatchResult.Confident(top.entry, top.score)
        }

        return AppMatchResult.Ambiguous(scored.take(3).map { it.entry }, top.score)
    }

    private fun scoreEntry(query: String, entry: AppEntry): Float {
        if (entry.normalized == query || entry.aliases.contains(query)) {
            return 1.0f
        }

        if (entry.normalized.startsWith(query) || entry.aliases.any { it.startsWith(query) }) {
            return 0.88f
        }

        var best = 0.0f
        val targets = buildList {
            add(entry.normalized)
            addAll(entry.aliases)
            addAll(entry.normalized.split(' ').filter { it.length >= 2 })
        }

        for (target in targets) {
            val jw = jaroWinkler(query, target)
            val lev = normalizedLevenshtein(query, target)
            val combined = max(jw, lev)
            if (combined > best) {
                best = combined
            }
        }

        return best
    }

    private fun normalize(input: String): String {
        return input
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun normalizedLevenshtein(a: String, b: String): Float {
        if (a == b) return 1.0f
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0f

        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }

        return 1.0f - (prev[b.length].toFloat() / maxLen.toFloat())
    }

    private fun jaroWinkler(s1: String, s2: String): Float {
        if (s1 == s2) return 1.0f
        val len1 = s1.length
        val len2 = s2.length
        if (len1 == 0 || len2 == 0) return 0.0f

        val matchDistance = max(len1, len2) / 2 - 1
        val s1Matches = BooleanArray(len1)
        val s2Matches = BooleanArray(len2)

        var matches = 0
        for (i in 0 until len1) {
            val start = max(0, i - matchDistance)
            val end = min(i + matchDistance + 1, len2)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }

        if (matches == 0) return 0.0f

        var transpositions = 0
        var k = 0
        for (i in 0 until len1) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) transpositions++
            k++
        }

        val m = matches.toFloat()
        val jaro = (m / len1 + m / len2 + (m - transpositions / 2.0f) / m) / 3.0f

        var prefix = 0
        val maxPrefix = min(4, min(len1, len2))
        while (prefix < maxPrefix && s1[prefix] == s2[prefix]) {
            prefix++
        }

        return jaro + prefix * 0.1f * (1.0f - jaro)
    }
}
