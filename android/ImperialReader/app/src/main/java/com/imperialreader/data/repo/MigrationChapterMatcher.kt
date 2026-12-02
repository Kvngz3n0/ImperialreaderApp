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
    private val numbered = Regex("""\b(?:chapter|ch|episode|ep)\s*[.#]?\s*0*(\d+(?:\.\d+)?)\b""")
    private val plainNumbered = Regex("""^\s*(?:chapter|ch|episode|ep)\s*[.#]?\s*0*(\d+(?:\.\d+)?)\s*$""")
    private val wholeNumber = Regex("""^\s*0*(\d+(?:\.\d+)?)\s*$""")
    private val volume = Regex("""\b(?:volume|vol)\s*[.#]?\s*0*(\d+)\b""")
    private val special = Regex("""\b(?:special|extra|bonus|side|omake|prologue|epilogue|interlude|one[\s-]*shot)\b""")
    private val part = Regex("""\b(?:part|pt)\s*(\d+|[a-z])\b""")
    private val spaces = Regex("""\s+""")
    private val titleNumber = Regex("""\b(?:(?:chapter|ch|episode|ep)\s*[.#]?\s*0*\d+(?:\.\d+)?|(?:volume|vol)\s*[.#]?\s*0*\d+)\b""")
    private val normalizedCache = object : LinkedHashMap<Chapter, String?>(16_384, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Chapter, String?>?): Boolean =
            size > MAX_CACHED_CHAPTERS
    }

    private fun key(chapter: Chapter): String? = synchronized(normalizedCache) {
        if (normalizedCache.containsKey(chapter)) return@synchronized normalizedCache[chapter]
        normalize(chapter).also { normalizedCache[chapter] = it }
    }

    private fun normalize(chapter: Chapter): String? {
        val text = chapter.name.lowercase(Locale.ROOT)
        if (text.isBlank()) return null
        val plain = plainNumbered.matchEntire(text)?.groupValues?.get(1)
        if (plain != null) {
            val integer = plain.substringBefore('.').trimStart('0').ifEmpty { "0" }
            val fraction = plain.substringAfter('.', "").trimEnd('0')
            return "number:none:none:$integer" + if (fraction.isEmpty()) "" else ".$fraction"
        }
        val seasonNumber = season.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val volumeNumber = volume.find(text)?.groupValues?.get(1)?.toIntOrNull()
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
        return "number:${seasonNumber ?: "none"}:${volumeNumber ?: "none"}:$canonical"
    }

    fun compare(left: List<Chapter>, right: List<Chapter>): Comparison {
        val localKeys = HashMap<Chapter, String?>(left.size + right.size)
        fun keys(chapters: List<Chapter>): List<String?> = chapters.map { chapter ->
            if (localKeys.containsKey(chapter)) localKeys.getValue(chapter)
            else key(chapter).also { localKeys[chapter] = it }
        }
        fun index(keys: List<String?>): Map<String, Int> {
            val result = HashMap<String, Int>(keys.size)
            keys.forEachIndexed { index, key ->
                key?.let { result[it] = if (result.containsKey(it)) -1 else index }
            }
            return result
        }
        val leftKeys = keys(left)
        val leftIndex = index(leftKeys)
        val rightIndex = index(keys(right))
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

    /**
     * Maps only source chapters whose state must be transferred. Exact normalized matches win;
     * remaining chapters use title, then nearest chapter number, then relative list position.
     * Destination chapters may be reused when providers expose fewer chapters than the source.
     */
    fun mapProgress(
        source: List<Chapter>,
        destination: List<Chapter>,
        sourceIndexes: Collection<Int>
    ): Map<Int, Int> {
        if (source.isEmpty() || destination.isEmpty() || sourceIndexes.isEmpty()) return emptyMap()
        val exact = compare(source, destination).pairs.toMap().toMutableMap()
        val usedDestinations = exact.values.toMutableSet()

        for (sourceIndex in sourceIndexes.distinct().sorted()) {
            if (sourceIndex !in source.indices || exact.containsKey(sourceIndex)) continue
            val sourceChapter = source[sourceIndex]
            val sourceTitle = title(sourceChapter)
            val sourceNumber = number(sourceChapter)
            val chosen = destination.indices.minWithOrNull(
                compareBy<Int>(
                    { destinationIndex ->
                        val sourceVolume = volumeNumber(sourceChapter)
                        val destinationVolume = volumeNumber(destination[destinationIndex])
                        if (sourceVolume != null && destinationVolume != null && sourceVolume != destinationVolume) 1 else 0
                    },
                    { destinationIndex ->
                        if (sourceTitle != null && sourceTitle == title(destination[destinationIndex])) 0 else 1
                    },
                    { destinationIndex ->
                        val destinationNumber = number(destination[destinationIndex])
                        if (sourceNumber != null && destinationNumber != null) {
                            kotlin.math.abs(sourceNumber - destinationNumber)
                        } else {
                            Double.POSITIVE_INFINITY
                        }
                    },
                    { destinationIndex ->
                        kotlin.math.abs(
                            sourceIndex.toDouble() / source.lastIndex.coerceAtLeast(1) -
                                destinationIndex.toDouble() / destination.lastIndex.coerceAtLeast(1)
                        )
                    },
                    { if (it in usedDestinations) 1 else 0 },
                    { it }
                )
            ) ?: continue
            exact[sourceIndex] = chosen
            usedDestinations += chosen
        }
        val requestedIndexes = sourceIndexes.toSet()
        return exact.filterKeys { it in requestedIndexes }
    }

    private fun title(chapter: Chapter): String? {
        val text = marks.replace(Normalizer.normalize(chapter.name.lowercase(Locale.ROOT), Normalizer.Form.NFD), "")
        val withoutNumber = titleNumber.replace(text, " ")
        val normalized = spaces.replace(punctuation.replace(withoutNumber, " ").trim(), " ")
        return normalized.takeIf(String::isNotBlank)
    }

    private fun number(chapter: Chapter): Double? {
        val parsed = numbered.find(chapter.name.lowercase(Locale.ROOT))?.groupValues?.get(1)
            ?: wholeNumber.matchEntire(chapter.name)?.groupValues?.get(1)
        return (parsed?.toDoubleOrNull() ?: chapter.number.takeIf { it.isFinite() && it >= 0f }?.toDouble())
            ?.takeIf(Double::isFinite)
    }

    private fun volumeNumber(chapter: Chapter): Int? =
        volume.find(chapter.name.lowercase(Locale.ROOT))?.groupValues?.get(1)?.toIntOrNull()

    private const val MAX_CACHED_CHAPTERS = 20_000
}
