package com.imperialreader.data.repo

import java.text.Normalizer
import java.util.Locale

/** Title matching used by mass migration's "Auto-match all". Pure functions so they can be unit-tested. */
object MigrationMatcher {
    /** At or above this a match is accepted immediately and the remaining destination sources are not searched. */
    const val CONFIDENT = 0.92

    /** Below this a candidate is never auto-accepted; the entry is left for manual review. */
    const val ACCEPT = 0.72

    private val stopWords = setOf("the", "a", "an", "of", "and", "to", "in")
    private val releaseTag = Regex("""[(\[{]\s*(?:official|official translation|colored|colour(?:ed)?|full color)\s*[)\]}]""", RegexOption.IGNORE_CASE)
    private val nonWord = Regex("""[^\p{L}\p{N}\s]""")
    private val combiningMarks = Regex("""\p{Mn}+""")
    private val spaces = Regex("""\s+""")
    private val installment = Regex("""\b(?:season|part|volume|vol|sequel|prequel|remake|spin off|spinoff|side story|ii|iii|iv|\d+)\b""")

    fun normalize(title: String): String {
        val stripped = Normalizer.normalize(title, Normalizer.Form.NFD).replace(combiningMarks, "")
        return stripped.lowercase(Locale.ROOT)
            .replace(releaseTag, " ")
            .replace("&", " and ")
            .replace(nonWord, " ")
            .replace(spaces, " ")
            .trim()
    }

    /** 0.0 (unrelated) .. 1.0 (same title once case, punctuation and "(Official)"-style tags are ignored). */
    fun similarity(a: String, b: String): Double {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val qualifiersA = installment.findAll(na).map { it.value }.toSet()
        val qualifiersB = installment.findAll(nb).map { it.value }.toSet()
        val ta = na.split(' ').filter { it !in stopWords }.toSet()
        val tb = nb.split(' ').filter { it !in stopWords }.toSet()
        val jaccard = if (ta.isEmpty() || tb.isEmpty()) 0.0 else ta.intersect(tb).size.toDouble() / ta.union(tb).size
        val edit = 1.0 - levenshtein(na, nb).toDouble() / maxOf(na.length, nb.length)
        val score = maxOf(jaccard, edit)
        if (qualifiersA != qualifiersB) return minOf(score, ACCEPT - 0.01)
        if (ta != tb && (ta.containsAll(tb) || tb.containsAll(ta))) return minOf(score, CONFIDENT - 0.01)
        return score
    }

    fun score(title: String, author: String?, artist: String?, candidate: String, candidateAuthor: String?, candidateArtist: String?): Double {
        val titleScore = similarity(title, candidate)
        if (titleScore < ACCEPT) return titleScore
        val pairs = listOf(author to candidateAuthor, artist to candidateArtist)
            .filter { !it.first.isNullOrBlank() && !it.second.isNullOrBlank() }
        if (pairs.isEmpty()) return titleScore
        val agrees = pairs.count { normalize(it.first.orEmpty()) == normalize(it.second.orEmpty()) }
        return if (agrees != pairs.size) minOf(titleScore, CONFIDENT - 0.01)
        else minOf(1.0, titleScore * 0.95 + 0.05)
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}
