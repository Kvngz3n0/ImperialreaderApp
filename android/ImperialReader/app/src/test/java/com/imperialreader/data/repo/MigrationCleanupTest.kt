package com.imperialreader.data.repo

import com.imperialreader.data.db.ChapterEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationCleanupTest {
    private fun chapter(id: Long, name: String, read: Boolean = false, bookmark: Boolean = false, page: Int = 0) =
        ChapterEntity(id = id, mangaId = 1, url = "$id", name = name, read = read, bookmark = bookmark, lastPageRead = page)

    @Test
    fun requiresAllProgressAndBookmarksToBePreserved() {
        val source = listOf(chapter(1, "Chapter 1", read = true, bookmark = true, page = 5))
        assertTrue(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Ch 1", read = true, bookmark = true, page = 8))))
        assertFalse(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Ch 1", read = true, bookmark = false, page = 8))))
        assertFalse(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Ch 1", read = true, bookmark = true, page = 4))))
    }

    @Test
    fun mapsProgressWithoutRequiringIdenticalChapterLists() {
        val source = listOf(chapter(1, "Chapter 1", read = true))
        assertFalse(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Ch 1"), chapter(3, "Chapter 1"))))
        assertTrue(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Chapter 2", read = true))))
        assertFalse(MigrationCleanup.progressTransferred(listOf(chapter(1, "Chapter 1", read = true)), emptyList()))
        assertTrue(MigrationCleanup.progressTransferred(emptyList(), listOf(chapter(2, "Chapter 1"))))
    }

    @Test
    fun missingChaptersWithoutProgressDoNotPreventReplacement() {
        val source = listOf(chapter(1, "Chapter 1", read = true), chapter(2, "Chapter 2"))
        val destination = listOf(chapter(3, "Chapter 1", read = true, bookmark = true))
        assertTrue(MigrationCleanup.progressTransferred(source, destination))
        assertTrue(MigrationCleanup.progressTransferred(source.map { it.copy(bookmark = true) }, destination))
    }

    @Test
    fun missingProgressChapterMapsToClosestAvailableDestination() {
        val source = listOf(chapter(1, "Chapter 20: Finale", read = true, bookmark = true, page = 5))
        val destination = listOf(chapter(2, "Chapter 18: New title", read = true, bookmark = true, page = 6))
        assertTrue(MigrationCleanup.progressTransferred(source, destination))
    }
}
