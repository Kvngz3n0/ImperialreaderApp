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
    fun ambiguousOrMissingProgressKeepsOriginal() {
        val source = listOf(chapter(1, "Chapter 1", read = true))
        assertFalse(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Ch 1"), chapter(3, "Chapter 1"))))
        assertFalse(MigrationCleanup.progressTransferred(source, listOf(chapter(2, "Chapter 2", read = true))))
        assertFalse(MigrationCleanup.progressTransferred(listOf(chapter(1, "Chapter 1")), emptyList()))
        assertFalse(MigrationCleanup.progressTransferred(emptyList(), listOf(chapter(2, "Chapter 1"))))
    }

    @Test
    fun missingChaptersWithoutProgressDoNotPreventReplacement() {
        val source = listOf(chapter(1, "Chapter 1", read = true), chapter(2, "Chapter 2"))
        val destination = listOf(chapter(3, "Chapter 1", read = true))
        assertTrue(MigrationCleanup.progressTransferred(source, destination))
        assertFalse(MigrationCleanup.progressTransferred(source.map { it.copy(bookmark = true) }, destination))
    }
}
