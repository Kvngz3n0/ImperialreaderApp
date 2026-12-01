package com.imperialreader.data.repo

import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.SChapter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class MigrationComparisonBenchmarkTest {
    @Test
    fun comparesOriginalAndOptimizedAlgorithmsAtMigrationScales() {
        listOf(100, 1_000, 5_000, 10_000).forEach { size ->
            val left = (1..size).map { chapter(it, "Chapter ${it.toString().padStart(5, '0')}") }
            val right = ((size / 2 + 1)..(size + size / 2)).map { chapter(it, "Ch $it") }
            val expectedPairs = size - size / 2
            repeat(2) {
                originalV18Compare(left, right)
                optimizedCompare(left, right)
            }
            val oldMs = medianMillis(5) { originalV18Compare(left, right) }
            val newMs = medianMillis(5) { optimizedCompare(left, right) }
            val expected = Triple(expectedPairs, size - expectedPairs, right.size - expectedPairs)
            assertEquals(expected, originalV18Compare(left, right))
            assertEquals(expected, optimizedCompare(left, right))
            println("migration-comparison chapters=$size originalV18=${fmt(oldMs)}ms optimized=${fmt(newMs)}ms")
        }
    }

    private fun chapter(number: Int, name: String) =
        SChapter("chapter-$number", name, chapterNumber = number.toFloat())

    private fun originalV18Compare(left: List<SChapter>, right: List<SChapter>): Triple<Int, Int, Int> {
        val leftByKey = left.groupBy(CombinedSource::chapterKey)
        val rightByKey = right.groupBy(CombinedSource::chapterKey)
        val commonKeys = leftByKey.keys.intersect(rightByKey.keys)
        val common = commonKeys.map { key ->
            leftByKey.getValue(key).first().name to rightByKey.getValue(key).first().name
        }
        val leftOnly = left.filter { CombinedSource.chapterKey(it) !in rightByKey }.map { it.name }
        val rightOnly = right.filter { CombinedSource.chapterKey(it) !in leftByKey }.map { it.name }
        return Triple(common.size, leftOnly.size, rightOnly.size)
    }

    private fun optimizedCompare(left: List<SChapter>, right: List<SChapter>): Triple<Int, Int, Int> {
        val result = MigrationChapterMatcher.compare(
            left.map(MigrationChapterMatcher::from),
            right.map(MigrationChapterMatcher::from)
        )
        return Triple(result.pairs.size, result.leftOnly.size, result.rightOnly.size)
    }

    private fun medianMillis(iterations: Int, block: () -> Any): Double {
        val timings = LongArray(iterations) {
            val start = System.nanoTime()
            block()
            System.nanoTime() - start
        }
        timings.sort()
        return timings[timings.size / 2] / 1_000_000.0
    }

    private fun fmt(value: Double) = String.format(Locale.ROOT, "%.2f", value)
}
