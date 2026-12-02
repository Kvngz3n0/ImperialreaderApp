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

    @Test
    fun mapsProgressByTitleThenNearestNumberWhenProviderChaptersDiffer() {
        val source = listOf(c("Chapter 10: The Return"), c("Chapter 20: Final Battle"))
        val destination = listOf(c("Chapter 10: Return"), c("Chapter 18: Final Battle"))
        val mapping = MigrationChapterMatcher.mapProgress(source, destination, listOf(0, 1))
        assertEquals(mapOf(0 to 0, 1 to 1), mapping)

        val missingExactNumber = MigrationChapterMatcher.mapProgress(
            listOf(c("Chapter 20: Different Title")),
            listOf(c("Chapter 18: Destination Title")),
            listOf(0)
        )
        assertEquals(mapOf(0 to 0), missingExactNumber)
    }

    @Test
    fun reusesNearestDestinationForMoreProgressChaptersThanDestinationHas() {
        val mapping = MigrationChapterMatcher.mapProgress(
            listOf(c("Chapter 1"), c("Chapter 2"), c("Chapter 3")),
            listOf(c("Chapter 1"), c("Chapter 2")),
            listOf(0, 1, 2)
        )
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 1), mapping)
    }

    @Test
    fun nearestFallbackCanMergeIntoAnAlreadyMatchedDestination() {
        val mapping = MigrationChapterMatcher.mapProgress(
            listOf(c("Chapter 9"), c("Chapter 10")),
            listOf(c("Chapter 10"), c("Chapter 20")),
            listOf(0, 1)
        )
        assertEquals(mapOf(0 to 0, 1 to 0), mapping)
    }

    @Test
    fun usesVolumeMetadataWhenChapterNumbersRepeatAcrossVolumes() {
        val mapping = MigrationChapterMatcher.mapProgress(
            listOf(c("Volume 2 Chapter 1")),
            listOf(c("Volume 2 Chapter 8"), c("Volume 3 Chapter 1")),
            listOf(0)
        )
        assertEquals(mapOf(0 to 0), mapping)
    }
}
