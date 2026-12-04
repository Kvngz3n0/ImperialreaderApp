package com.imperialreader.data.repo

import com.imperialreader.App
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.PawchiveSource
import com.imperialreader.data.source.SManga
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class PawchiveIdentityIntegrationTest {
    @Test
    fun identicalCreatorNamesKeepSeparateRowsAndDoNotTriggerFalseDuplicates() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as App
        val first = SManga("https://pawchive.pw/patreon/user/63336773", "DDD", author = "Patreon", artist = "DDD")
        val second = first.copy(url = "https://pawchive.pw/patreon/user/87013064")
        val firstRow = app.repo.getOrCreate(PawchiveSource.ID, first)
        var secondId: Long? = null
        var combinedId: Long? = null
        try {
            app.db.mangaDao().setFavorite(firstRow.id, true, 1)
            app.db.chapterDao().insertAll(listOf(ChapterEntity(mangaId = firstRow.id, url = "post-one", name = "Post one", read = true)))
            val secondRow = app.repo.getOrCreate(PawchiveSource.ID, second)
            secondId = secondRow.id
            assertNotEquals(firstRow.id, secondRow.id)
            assertEquals(firstRow.id, app.repo.getOrCreate(PawchiveSource.ID, first).id)
            assertEquals(second.url, secondRow.url)
            assertTrue(app.repo.findDuplicates(secondRow).isEmpty())
            val combined = app.repo.getOrCreateCombined("DDD", listOf(CombinedSource.Member(PawchiveSource.ID, first.url)), null)
            combinedId = combined.id
            assertEquals(listOf(firstRow.id), app.repo.findDuplicates(combined).map { it.id })
            assertTrue(app.db.chapterDao().getAll(firstRow.id).single().read)
            assertTrue(app.db.chapterDao().getAll(secondRow.id).isEmpty())
        } finally {
            combinedId?.let { app.db.mangaDao().delete(it) }
            secondId?.let { app.db.mangaDao().delete(it) }
            app.db.mangaDao().delete(firstRow.id)
        }
    }
}
