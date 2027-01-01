package com.imperialreader.data.repo

import com.imperialreader.data.db.LOCAL_SOURCE_ID
import com.imperialreader.data.db.MangaEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryRefreshTargetsTest {
    @Test
    fun categoryRefreshIncludesOnlyOnlineFavoritesInThatCategory() {
        val entries = listOf(
            MangaEntity(source = "source", url = "a", title = "Default", categoryId = 0),
            MangaEntity(source = "source", url = "b", title = "Selected", categoryId = 7),
            MangaEntity(source = "source", url = "c", title = "Other", categoryId = 8),
            MangaEntity(source = LOCAL_SOURCE_ID, url = "file:///local.cbz", title = "Local", categoryId = 7)
        )

        assertEquals(listOf("Default"), libraryRefreshTargets(entries, 0).map { it.title })
        assertEquals(listOf("Selected"), libraryRefreshTargets(entries, 7).map { it.title })
        assertEquals(listOf("Default", "Selected", "Other"), libraryRefreshTargets(entries, null).map { it.title })
    }
}
