package com.imperialreader.data.repo

import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.source.SChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterSyncPlannerTest {
    @Test
    fun canonicalDuplicateChapterUpdatesMetadataWithoutReplacingProgressOrAddingRows() {
        val existing = ChapterEntity(
            id = 12, mangaId = 4, url = "http://www.example.org/series/ch-1/",
            name = "Old name", read = true, bookmark = true, lastPageRead = 7, downloaded = true
        )
        val plan = ChapterSyncPlanner.plan(
            mangaId = 4,
            existing = listOf(existing),
            chapters = listOf(
                SChapter("https://example.org/series/ch-1?utm_source=feed", "Chapter 1: New name"),
                SChapter("https://example.org/series/ch-1/", "Duplicate URL")
            ),
            trackUpdates = true,
            now = 100L
        )
        assertTrue(plan.insert.isEmpty())
        assertEquals(1, plan.update.size)
        assertEquals(12L, plan.update.single().id)
        assertEquals("Chapter 1: New name", plan.update.single().name)
        assertTrue(existing.read && existing.bookmark && existing.downloaded)
        assertEquals(7, existing.lastPageRead)
    }

    @Test
    fun insertsOnlyUniqueNewChapterUrlsAndPreservesFirstSyncSemantics() {
        val plan = ChapterSyncPlanner.plan(
            mangaId = 4,
            existing = emptyList(),
            chapters = listOf(
                SChapter("https://example.org/one", "Chapter 1"),
                SChapter("http://www.example.org/one/", "Duplicate"),
                SChapter("https://example.org/two", "Chapter 2")
            ),
            trackUpdates = true,
            now = 100L
        )
        assertEquals(2, plan.insert.size)
        assertTrue(plan.firstSync)
        assertTrue(plan.insert.all { it.dateFetch == 0L })
    }
}
