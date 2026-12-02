package com.imperialreader.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

class MigrationChapterMatcherTest {
    private fun c(name: String, number: Float = -1f) = MigrationChapterMatcher.Chapter(name, number)

    @Test
    fun matchesDecimalAndRenamedNumberedChaptersWithoutUsingOrder() {
        val result = MigrationChapterMatcher.compare(
            listOf(c("Chapter 001.50"), c("Chapter 2: Old name")),
            listOf(c("Ch 2: New name"), c("Chapter 1.5"))
        )
        assertEquals(setOf(0 to 1, 1 to 0), result.pairs.toSet())
        assertEquals(emptyList<Int>(), result.leftOnly)
    }

    @Test
    fun matchesCommonPunctuatedChapterNumbers() {
        val result = MigrationChapterMatcher.compare(
            listOf(c("Ch. 001.50"), c("Chapter #02")),
            listOf(c("Chapter 1.5"), c("Ch 2: Different title"))
        )
        assertEquals(listOf(0 to 0, 1 to 1), result.pairs)
        assertEquals(emptyList<Int>(), result.leftOnly)
    }

    @Test
    fun leavesDuplicateSeasonAndSpecialChaptersUnmatched() {
        val result = MigrationChapterMatcher.compare(
            listOf(c("Chapter 1"), c("Chapter 1"), c("Season 2 Chapter 3"),
                c("Special Chapter 4"), c("Prologue")),
            listOf(c("Chapter 1"), c("Chapter 3"), c("Chapter 4"), c("Prologue"))
        )
        assertEquals(listOf(4 to 3), result.pairs)
        assertEquals(listOf(0, 1, 2, 3), result.leftOnly)
        assertEquals(listOf(0, 1, 2), result.rightOnly)
    }

    @Test
    fun handlesLargeListsAndMissingChapters() {
        val left = (1..10000).map { c("Chapter $it") }
        val right = (5001..15000).map { c("Chapter $it") }
        val result = MigrationChapterMatcher.compare(left, right)
        assertEquals(5000, result.pairs.size)
        assertEquals(5000, result.leftOnly.size)
        assertEquals(5000, result.rightOnly.size)
    }
}
