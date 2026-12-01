package com.imperialreader.data.repo

import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.source.SChapter
import java.text.Normalizer
import java.util.Locale

internal object MigrationChapterMatcher {
    data class Chapter(val name: String, val number: Float)
    data class Comparison(val pairs: List<Pair<Int, Int>>, val leftOnly: List<Int>, val rightOnly: List<Int>)

    fun from(chapter: SChapter) = Chapter(chapter.name, chapter.chapterNumber)
    fun from(chapter: ChapterEntity) = Chapter(chapter.name, chapter.chapterNumber)

    private val marks = Regex("""\p{Mn}+""")
    private val punctuation = Regex("""[^\p{L}\p{N}]+""")
    private val season = Regex("""\b(?:season|saison|s)\s*0*(\d+)\b""")
    private val numbered = Regex("""\b(?:chapter|ch|episode|ep)\s*0*(\d+(?:\.\d+)?)\b""")
    private val plainNumbered = Regex("""^\s*(?:chapter|ch|episode|ep)\s*0*(\d+(?:\.\d+)?)\s*$""")
    private val wholeNumber = Regex("""^\s*0*(\d+(?:\.\d+)?)\s*$""")
    private val special = Regex("""\b(?:special|extra|bonus|side|omake|prologue|epilogue|interlude|one[\s-]*shot)\b""")
    private val part = Regex("""\b(?:part|pt)\s*(\d+|[a-z])\b""")
    private val spaces = Regex("""\s+""")

    private fun key(chapter: Chapter): String? {
        val text = chapter.name.lowercase(Locale.ROOT)
        if (text.isBlank()) return null
        val plain = plainNumbered.matchEntire(text)?.groupValues?.get(1)
        if (plain != null) {
            val integer = plain.substringBefore('.').trimStart('0').ifEmpty { "0" }
            val fraction = plain.substringAfter('.', "").trimEnd('0')
            return "number:none:$integer" + if (fraction.isEmpty()) "" else ".$fraction"
        }
        val seasonNumber = season.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val partNumber = part.find(text)?.groupValues?.get(1)
        fun titleKey(): String? {
            val normalized = marks.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "")
            val title = spaces.replace(punctuation.replace(normalized, " ").trim(), " ")
            return title.takeIf { it.isNotBlank() }?.let { "title:$it" }
        }
        if (special.containsMatchIn(text) || partNumber != null) return titleKey()
        val parsed = numbered.find(text)?.groupValues?.get(1)
            ?: wholeNumber.matchEntire(text)?.groupValues?.get(1)
        val number = parsed ?: chapter.number.takeIf {
            text.none(Char::isDigit) && it.isFinite() && it >= 0f
        }?.toString()
        if (number == null) return titleKey()
        val canonical = number.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: return null
        return "number:${seasonNumber ?: "none"}:$canonical"
    }

    fun compare(left: List<Chapter>, right: List<Chapter>): Comparison {
        fun index(keys: List<String?>): Map<String, Int> {
            val result = HashMap<String, Int>(keys.size)
            keys.forEachIndexed { index, key ->
                key?.let { result[it] = if (result.containsKey(it)) -1 else index }
            }
            return result
        }
        val leftKeys = left.map(::key)
        val leftIndex = index(leftKeys)
        val rightIndex = index(right.map(::key))
        val leftMatched = BooleanArray(left.size)
        val rightMatched = BooleanArray(right.size)
        val pairs = ArrayList<Pair<Int, Int>>()
        leftKeys.forEachIndexed { leftPosition, key ->
            val rightPosition = rightIndex[key]
            if (key != null && leftIndex[key] == leftPosition && rightPosition != null && rightPosition >= 0) {
                pairs += leftPosition to rightPosition
                leftMatched[leftPosition] = true
                rightMatched[rightPosition] = true
            }
        }
        return Comparison(pairs, left.indices.filter { !leftMatched[it] }, right.indices.filter { !rightMatched[it] })
    }
}
