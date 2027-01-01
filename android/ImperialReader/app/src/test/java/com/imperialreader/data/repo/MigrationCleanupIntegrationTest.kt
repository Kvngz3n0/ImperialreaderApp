package com.imperialreader.data.repo

import com.imperialreader.App
import com.imperialreader.data.book.BookItem
import com.imperialreader.data.book.BookSource
import com.imperialreader.data.book.NovelChapter
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.PawchiveSource
import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class MigrationCleanupIntegrationTest {
    private lateinit var app: App
    private lateinit var title: String

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication() as App
        app.prefs.storageUri = null
        app.getSharedPreferences("migration_cleanup", 0).edit().clear().commit()
        app.db.readingSessionDao().getAllManga().forEach { app.db.mangaDao().delete(it.id) }
        title = "cleanup-${UUID.randomUUID()}"
        repeat(100) {
            try {
                app.downloads.withIdleDownloads { }
                return@runBlocking
            } catch (e: IOException) {
                delay(20)
            }
        }
        error("Download queue did not finish restoring")
    }

    private suspend fun entry(source: String, url: String, name: String = title): MangaEntity {
        val dao = app.db.mangaDao()
        val id = dao.insert(MangaEntity(source = source, url = url, title = name, favorite = true, initialized = true))
        return requireNotNull(dao.getById(id))
    }

    private suspend fun chapter(manga: MangaEntity, read: Boolean = true, downloaded: Boolean = false): ChapterEntity {
        val dao = app.db.chapterDao()
        dao.insertAll(listOf(ChapterEntity(mangaId = manga.id, url = "1", name = "Chapter 1", read = read,
            bookmark = read, lastPageRead = if (read) 5 else 0, downloaded = downloaded)))
        return dao.getAll(manga.id).single()
    }

    private fun download(manga: MangaEntity, chapter: ChapterEntity): File {
        val dir = requireNotNull(app.storage.chapterDir(manga, chapter, create = true))
        return File(requireNotNull(dir.uri.path), "001.jpg").apply { writeText("download") }
    }

    @Test
    fun existingEntryUpdatesUrlUnlessDownloadPathsMustBePreserved() = runBlocking {
        val source = entry("url-source", "http://www.example.org/series/", title)
        val updated = app.repo.getOrCreate(source.source, SManga("https://example.org/series", "Updated"))
        assertEquals(source.id, updated.id)
        assertEquals("https://example.org/series", updated.url)
        chapter(updated, downloaded = true)
        val preserved = app.repo.getOrCreate(
            source.source, SManga("http://www.example.org/series/", "Renamed"), preserveDownloadPaths = true
        )
        assertEquals(updated.url, preserved.url)
        assertEquals(updated.title, preserved.title)
    }

    @Test
    fun combinedTitleFallbackKeepsPawchiveAccountsDistinct() = runBlocking {
        val first = CombinedSource.Member("source-a", "https://example.org/a")
        val second = CombinedSource.Member("source-b", "https://example.org/b")
        val original = app.repo.getOrCreateCombined(title, listOf(first), null)
        val merged = app.repo.getOrCreateCombined(title, listOf(second), null)
        assertEquals(original.id, merged.id)
        assertEquals(setOf(first, second), CombinedSource.decode(merged.url).toSet())

        val pawOne = CombinedSource.Member(PawchiveSource.ID, "https://pawchive.pw/patreon/user/1")
        val pawTwo = CombinedSource.Member(PawchiveSource.ID, "https://pawchive.pw/patreon/user/2")
        val accountOne = app.repo.getOrCreateCombined(title, listOf(pawOne), null)
        val accountTwo = app.repo.getOrCreateCombined(title, listOf(pawTwo), null)
        assertTrue(accountOne.id != original.id)
        assertTrue(accountOne.id != accountTwo.id)
        assertEquals(accountOne.id, app.repo.getOrCreateCombined(title, listOf(pawOne), null).id)
    }

    @Test
    fun successfulCleanupDeletesOnlyOriginalDownloadsAndIsIdempotent() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        val old = chapter(source, downloaded = true)
        val new = chapter(target, downloaded = true)
        val oldFile = download(source, old)
        val newFile = download(target, new)
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        val library = app.db.mangaDao().observeLibrary().first().map { it.manga.id }
        assertFalse(source.id in library)
        assertTrue(target.id in library)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(target.id)).favorite)
        assertFalse(oldFile.exists())
        assertTrue(newFile.exists())
        val saved = app.db.chapterDao().getAll(target.id).single()
        assertTrue(saved.read && saved.bookmark && saved.downloaded)
        assertEquals(5, saved.lastPageRead)
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        assertTrue(newFile.exists())
    }

    @Test
    fun keepPreservesSourceDownloadsAndDestinationProgressForBothMigrationManagers() = runBlocking {
        val manga = entry("old-manga", "manga", "$title-manga")
        val mangaTarget = entry("new-manga", "manga-target", "$title-manga-target")
        val mangaChapter = chapter(manga, downloaded = true)
        val mangaDestinationChapter = chapter(mangaTarget, read = false, downloaded = true)
        val mangaFile = download(manga, mangaChapter)
        val destinationFile = download(mangaTarget, mangaDestinationChapter)
        val details = SManga("manga-target", "Renamed destination")
        val snapshot = MigrationChapterLoader.Snapshot(details, listOf(SChapter("1", "Chapter 1: renamed")))
        MigrationCleanup(app).migrateAndRemove(manga, MigrationDownloads.KEEP) {
            val result = MangaMigrationManager(app.repo).migrate(
                manga, details, mangaTarget.source, preparedTarget = snapshot
            )
            result to result.manga.id
        }
        assertTrue(mangaFile.exists())
        assertTrue(app.db.chapterDao().getAll(manga.id).single().downloaded)
        assertFalse(requireNotNull(app.db.mangaDao().getById(manga.id)).favorite)
        assertFalse(app.db.mangaDao().observeLibrary().first().any { it.manga.id == manga.id })
        assertTrue(app.db.mangaDao().observeLibrary().first().any { it.manga.id == mangaTarget.id })
        assertTrue(destinationFile.exists())
        val saved = app.db.chapterDao().getAll(mangaTarget.id).single()
        assertTrue(saved.downloaded && saved.read && saved.bookmark)
        assertEquals(5, saved.lastPageRead)
        MigrationCleanup(app).migrateAndRemove(manga, MigrationDownloads.DELETE) { Unit to mangaTarget.id }
        assertTrue(mangaFile.exists())
        assertTrue(app.db.chapterDao().getAll(manga.id).single().downloaded)

        val novel = entry("old-novel", "novel", "$title-novel")
        val novelChapter = chapter(novel, downloaded = true)
        val novelFile = download(novel, novelChapter)
        val fake = object : BookSource {
            override val id = "test-novel"
            override val name = "Test Novel"
            override val isWebNovel = true
            override suspend fun chapters(item: BookItem) = listOf(NovelChapter("Chapter 1", "1"))
            override suspend fun popular(page: Int) = emptyList<BookItem>()
            override suspend fun search(query: String, page: Int) = emptyList<BookItem>()
        }
        val item = BookItem(fake.id, fake.name, "new-novel", title, null, null, null)
        val result = MigrationCleanup(app).migrateAndRemove(novel, MigrationDownloads.KEEP) {
            val migrated = BookMigrationManager(app.repo) { fake }.migrate(novel, item)
            migrated to migrated.manga.id
        }
        assertTrue(novelFile.exists())
        assertTrue(app.db.chapterDao().getAll(novel.id).single().downloaded)
        assertFalse(requireNotNull(app.db.mangaDao().getById(novel.id)).favorite)
        val library = app.db.mangaDao().observeLibrary().first().map { it.manga.id }
        assertFalse(novel.id in library)
        assertTrue(result.manga.id in library)
        assertTrue(app.db.chapterDao().getAll(result.manga.id).single().bookmark)
    }

    @Test
    fun bothChoicesLeaveDownloadsWhenMigrationFailsOrIsIncomplete() = runBlocking {
        for (choice in MigrationDownloads.entries) {
            val source = entry("original-source", "source-$choice", "$title-$choice")
            val target = entry("destination-source", "target-$choice", "$title-target-$choice")
            val old = chapter(source, downloaded = true)
            val file = download(source, old)
            chapter(target, read = false)
            try {
                MigrationCleanup(app).migrateAndRemove<Unit>(source, choice) { throw IOException("offline") }
                error("Migration should fail")
            } catch (_: IOException) { }
            try {
                MigrationCleanup(app).migrateAndRemove(source, choice) { Unit to target.id }
                error("Incomplete transfer should fail")
            } catch (_: IOException) { }
            assertTrue(file.exists())
            assertTrue(app.db.chapterDao().getAll(source.id).single().downloaded)
            assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        }
    }

    @Test
    fun differentChapterCountsDoNotBlockCleanupAfterProgressIsTransferred() = runBlocking {
        val source = entry("old", "missing-source")
        val target = entry("new", "missing-target")
        val original = chapter(source, downloaded = true)
        val file = download(source, original)
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "2", name = "Chapter 2")
        ))
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = target.id, url = "destination-1", name = "Ch 1: Renamed",
                read = true, bookmark = true, lastPageRead = 7)
        ))
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        assertFalse(file.exists())
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        val persisted = app.db.chapterDao().getAll(target.id).single()
        assertTrue(persisted.read && persisted.bookmark)
        assertEquals(7, persisted.lastPageRead)
    }

    @Test
    fun missingChapterWithoutProgressDoesNotLeaveDuplicateInLibrary() = runBlocking {
        val source = entry("old", "source")
        val target = entry("new", "target")
        chapter(source)
        chapter(target)
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "2", name = "Chapter 2")
        ))
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.KEEP) { Unit to target.id }
        val ids = app.db.mangaDao().observeLibrary().first().map { it.manga.id }
        assertFalse(source.id in ids)
        assertTrue(target.id in ids)
    }

    @Test
    fun migrationMapsProgressToClosestChapterAndMergesDestinationState() = runBlocking {
        val source = entry("old", "fallback-source")
        val target = entry("new", "fallback-target")
        app.db.mangaDao().update(source.copy(categoryId = 3))
        val sourceWithCategory = requireNotNull(app.db.mangaDao().getById(source.id))
        app.prefs.setReaderModeFor(source.id, 0)
        app.prefs.setReaderModeFor(target.id, 2)
        val original = ChapterEntity(
            mangaId = source.id, url = "source-id-20", name = "Chapter 20: Finale",
            read = true, bookmark = false, lastPageRead = 5
        )
        app.db.chapterDao().insertAll(listOf(original))
        val persistedOriginal = app.db.chapterDao().getAll(source.id).single()
        app.db.historyDao().upsert(HistoryEntity(chapterId = persistedOriginal.id, lastRead = 123L))
        val existing = ChapterEntity(
            mangaId = target.id, url = "destination-id-18", name = "Chapter 18: New Finale",
            read = false, bookmark = true, lastPageRead = 8
        )
        app.db.chapterDao().insertAll(listOf(existing))
        val manager = MangaMigrationManager(app.repo)
        val migrated = manager.migrate(
            sourceWithCategory,
            SManga(target.url, target.title),
            target.source,
            preparedTarget = MigrationChapterLoader.Snapshot(
                SManga(target.url, target.title),
                listOf(SChapter("destination-id-18", "Chapter 18: New Finale"))
            )
        )
        assertEquals(1, migrated.copiedChapters)
        assertEquals(0, migrated.unmatchedChapters)
        val persisted = app.db.chapterDao().getAll(target.id).single()
        assertTrue(persisted.read && persisted.bookmark)
        assertEquals(8, persisted.lastPageRead)
        val history = app.db.historyDao().forManga(target.id).single()
        assertEquals(persisted.id, history.chapterId)
        assertEquals(123L, history.lastRead)
        assertEquals(3L, migrated.manga.categoryId)
        assertEquals(2, app.prefs.readerModeFor(target.id))
        app.prefs.sp.edit().remove("reader_mode_${target.id}").commit()
        val migratedWithoutDestinationSetting = manager.migrate(
            sourceWithCategory,
            SManga(target.url, target.title),
            target.source,
            preparedTarget = MigrationChapterLoader.Snapshot(
                SManga(target.url, target.title),
                listOf(SChapter("destination-id-18", "Chapter 18: New Finale"))
            )
        )
        assertEquals(0, app.prefs.readerModeFor(target.id))
        MigrationCleanup(app).retryCleanup(
            sourceWithCategory, migratedWithoutDestinationSetting.manga.id, MigrationDownloads.KEEP
        )
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun cancellationBeforeMigrationCompletesPreservesDownloadsForBothChoices() = runBlocking {
        for (choice in MigrationDownloads.entries) {
            val source = entry("old", "cancel-$choice", "$title-cancel-$choice")
            val file = download(source, chapter(source, downloaded = true))
            val entered = CompletableDeferred<Unit>()
            val job = async {
                MigrationCleanup(app).migrateAndRemove<Unit>(source, choice) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            entered.await()
            job.cancelAndJoin()
            assertTrue(file.exists())
            assertTrue(app.db.chapterDao().getAll(source.id).single().downloaded)
            assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        }
    }

    @Test
    fun massChoiceAppliesToSuccessesAndDoesNotTouchFailedEntries() = runBlocking {
        for (choice in MigrationDownloads.entries) {
            val successful = (1..2).map { index ->
                val source = entry("old", "$choice-$index", "$title-$choice-$index")
                val target = entry("new", "$choice-$index", "$title-target-$choice-$index")
                val file = download(source, chapter(source, downloaded = true))
                chapter(target)
                Triple(source, target, file)
            }
            val failed = entry("old", "$choice-failed", "$title-$choice-failed")
            val failedFile = download(failed, chapter(failed, downloaded = true))
            for ((source, target, _) in successful) {
                MigrationCleanup(app).migrateAndRemove(source, choice) { Unit to target.id }
            }
            try {
                MigrationCleanup(app).migrateAndRemove<Unit>(failed, choice) { throw IOException("offline") }
                error("Migration should fail")
            } catch (_: IOException) { }
            for ((source, _, file) in successful) {
                assertEquals(choice == MigrationDownloads.KEEP, file.exists())
                assertEquals(choice == MigrationDownloads.KEEP, app.db.chapterDao().getAll(source.id).single().downloaded)
                assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
            }
            val library = app.db.mangaDao().observeLibrary().first().map { it.manga.id }
            successful.forEach { (source, target, _) ->
                assertFalse(source.id in library)
                assertTrue(target.id in library)
            }
            assertTrue(failedFile.exists())
            assertTrue(requireNotNull(app.db.mangaDao().getById(failed.id)).favorite)
        }
    }

    @Test
    fun retryCleanupUsesSavedDestinationWithoutRepeatingMigration() = runBlocking {
        val source = entry("old", "source")
        val target = entry("new", "target")
        val file = download(source, chapter(source, downloaded = true))
        chapter(target)
        var migrations = 0
        val failing = MigrationCleanup(app) { _, _ -> throw IOException("storage unavailable") }
        val error = try {
            failing.migrateAndRemove(source, MigrationDownloads.DELETE) {
                migrations++
                Unit to target.id
            }
            error("Cleanup should fail")
        } catch (e: MigrationCleanupException) { e }
        assertTrue(file.exists())
        assertTrue(requireNotNull(app.db.mangaDao().getById(target.id)).favorite)
        val cleanup = MigrationCleanup(app)
        assertEquals(target.id, cleanup.pendingDestination(source, target.source, SManga(target.url, target.title)))
        val unrelated = entry("new", "unrelated", "$title-unrelated")
        chapter(unrelated)
        try {
            cleanup.retryCleanup(source, unrelated.id, MigrationDownloads.DELETE)
            error("Retry must not use a different destination")
        } catch (_: IOException) { }
        assertTrue(file.exists())
        cleanup.retryCleanup(source, error.destinationId, MigrationDownloads.DELETE)
        assertEquals(null, cleanup.pendingDestination(source, target.source, SManga(target.url, target.title)))
        assertEquals(1, migrations)
        assertFalse(file.exists())
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun sharedDownloadIsRetained() = runBlocking {
        val source = entry("shared-source", "source")
        val other = entry("shared-source", "other")
        val target = entry("destination-source", "target")
        val old = chapter(source, downloaded = true)
        val shared = chapter(other, downloaded = true)
        chapter(target)
        val file = download(source, old)
        assertEquals(app.storage.chapterDir(source, old, false)?.uri, app.storage.chapterDir(other, shared, false)?.uri)
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        assertTrue(file.exists())
        assertTrue(requireNotNull(app.db.mangaDao().getById(other.id)).favorite)
        assertTrue(app.db.chapterDao().getAll(other.id).single().downloaded)
        assertFalse(app.db.chapterDao().getAll(source.id).single().downloaded)
    }

    @Test
    fun sourceChaptersSharingAFolderAreCleanedOnce() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "1", name = "Untitled", chapterNumber = 1f, downloaded = true),
            ChapterEntity(mangaId = source.id, url = "2", name = "Untitled", chapterNumber = 2f, downloaded = true),
            ChapterEntity(mangaId = target.id, url = "1", name = "Chapter 1"),
            ChapterEntity(mangaId = target.id, url = "2", name = "Chapter 2")
        ))
        val originals = app.db.chapterDao().getAll(source.id)
        val file = download(source, originals.first())
        assertEquals(
            app.storage.chapterDir(source, originals.first(), false)?.uri,
            app.storage.chapterDir(source, originals.last(), false)?.uri
        )
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        assertFalse(file.exists())
        assertTrue(app.db.chapterDao().getAll(source.id).none { it.downloaded })
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun incompleteDownloadFilesAreAlsoRemoved() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        val old = chapter(source, downloaded = false)
        chapter(target)
        val partialFile = download(source, old)
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        assertFalse(partialFile.exists())
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun retryStillRequiresAValidSavedDestination() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        chapter(source)
        chapter(target)
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        app.db.mangaDao().setFavorite(target.id, false, 0L)
        try {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("A retry must verify the destination")
        } catch (_: IOException) { }
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun incompleteAndFailedCleanupKeepOriginalAndDestination() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        val old = chapter(source, downloaded = true)
        chapter(target, read = false)
        val file = download(source, old)
        try {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Incomplete transfer should fail")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(file.exists())
        val targetChapter = app.db.chapterDao().getAll(target.id).single()
        app.db.chapterDao().update(targetChapter.copy(read = true, bookmark = true, lastPageRead = 5))
        app.prefs.storageUri = "content://invalid/tree/unavailable"
        try {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Unavailable storage should fail")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(target.id)).favorite)
        app.prefs.storageUri = null
        MigrationCleanup(app).retryCleanup(source, target.id, MigrationDownloads.DELETE)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun cancelledCleanupDoesNotRemoveOriginal() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        chapter(source)
        chapter(target)
        val job = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
        }
        job.cancelAndJoin()
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
    }

    @Test
    fun mangaMigrationPreservesDestinationDownloadsAndRemovesOriginal() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        app.db.mangaDao().update(target.copy(categoryId = 42))
        app.prefs.setReaderModeFor(source.id, 0)
        app.prefs.setReaderModeFor(target.id, 2)
        val sourceChapter = chapter(source)
        val existing = chapter(target, read = false, downloaded = true)
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "2", name = "Chapter 2", read = true, sourceOrder = 1),
            ChapterEntity(mangaId = target.id, url = "2", name = "Chapter 2", sourceOrder = 1)
        ))
        val sourceSecond = app.db.chapterDao().getAll(source.id).first { it.url == "2" }
        val targetSecond = app.db.chapterDao().getAll(target.id).first { it.url == "2" }
        app.db.historyDao().upsert(HistoryEntity(chapterId = sourceChapter.id, lastRead = 123))
        app.db.historyDao().upsert(HistoryEntity(chapterId = sourceSecond.id, lastRead = 124))
        app.db.historyDao().upsert(HistoryEntity(chapterId = existing.id, lastRead = 200))
        val destinationFile = download(target, existing)
        val details = SManga("target", "A different destination title")
        val snapshot = MigrationChapterLoader.Snapshot(
            details, listOf(SChapter("1", "Chapter 1: renamed"), SChapter("2", "Chapter 2"))
        )
        MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) {
            val result = MangaMigrationManager(app.repo).migrate(
                source, details, target.source, preparedTarget = snapshot
            )
            result to result.manga.id
        }
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertEquals(target.title, requireNotNull(app.db.mangaDao().getById(target.id)).title)
        assertEquals(42L, requireNotNull(app.db.mangaDao().getById(target.id)).categoryId)
        assertEquals(2, app.prefs.readerModeFor(target.id))
        val saved = app.db.chapterDao().getAll(target.id).first { it.url == "1" }
        assertTrue(saved.read && saved.bookmark && saved.downloaded)
        assertEquals(5, saved.lastPageRead)
        assertEquals(existing.name, saved.name)
        assertTrue(destinationFile.exists())
        assertTrue(app.db.historyDao().forManga(source.id).isEmpty())
        assertEquals(200L, requireNotNull(app.db.historyDao().forChapter(existing.id)).lastRead)
        assertEquals(124L, requireNotNull(app.db.historyDao().forChapter(targetSecond.id)).lastRead)
    }

    @Test
    fun bookMigrationRemovesOriginalOnlyAfterSuccessfulTransfer() = runBlocking {
        val source = entry("old-novel", "source")
        val sourceChapter = chapter(source)
        app.db.historyDao().upsert(HistoryEntity(chapterId = sourceChapter.id, lastRead = 123))
        val fake = object : BookSource {
            override val id = "test-novel"
            override val name = "Test Novel"
            override val isWebNovel = true
            override suspend fun chapters(item: BookItem) = listOf(NovelChapter("Chapter 1", "1"))
            override suspend fun popular(page: Int) = emptyList<BookItem>()
            override suspend fun search(query: String, page: Int) = emptyList<BookItem>()
        }
        val item = BookItem(fake.id, fake.name, "target", title, null, null, null)
        val result = MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) {
            val migrated = BookMigrationManager(app.repo) { fake }.migrate(source, item)
            migrated to migrated.manga.id
        }
        val library = app.db.mangaDao().observeLibrary().first().map { it.manga.id }
        assertFalse(source.id in library)
        assertTrue(result.manga.id in library)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(result.manga.favorite)
        val saved = app.db.chapterDao().getAll(result.manga.id).single()
        assertTrue(saved.read && saved.bookmark)
        assertEquals(5, saved.lastPageRead)
        assertTrue(app.db.historyDao().forManga(source.id).isEmpty())
        assertEquals(123L, requireNotNull(app.db.historyDao().forChapter(saved.id)).lastRead)
    }

    @Test
    fun failureInOneMigrationDoesNotRemoveItOrAnotherEntry() = runBlocking {
        val failed = entry("original-source", "failed", "$title-failed")
        val other = entry("original-source", "other", "$title-other")
        val target = entry("destination-source", "target")
        chapter(failed)
        chapter(other)
        chapter(target)
        try {
            MigrationCleanup(app).migrateAndRemove<Unit>(failed, MigrationDownloads.DELETE) { throw IOException("source failed") }
            error("Migration should fail")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(failed.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(other.id)).favorite)
        MigrationCleanup(app).migrateAndRemove(other, MigrationDownloads.DELETE) { Unit to target.id }
        assertFalse(requireNotNull(app.db.mangaDao().getById(other.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(failed.id)).favorite)
    }

    @Test
    fun cancellingAnInFlightBookMigrationKeepsOriginalAndDownload() = runBlocking {
        val source = entry("old-novel", "source")
        val old = chapter(source, downloaded = true)
        val oldFile = download(source, old)
        val entered = CompletableDeferred<Unit>()
        val fake = object : BookSource {
            override val id = "test-novel"
            override val name = "Test Novel"
            override val isWebNovel = true
            override suspend fun chapters(item: BookItem): List<NovelChapter> {
                entered.complete(Unit)
                awaitCancellation()
            }
            override suspend fun popular(page: Int) = emptyList<BookItem>()
            override suspend fun search(query: String, page: Int) = emptyList<BookItem>()
        }
        val item = BookItem(fake.id, fake.name, "target", title, null, null, null)
        val job = async {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) {
                val migrated = BookMigrationManager(app.repo) { fake }.migrate(source, item)
                migrated to migrated.manga.id
            }
        }
        entered.await()
        job.cancelAndJoin()
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(oldFile.exists())
        assertEquals(null, app.db.mangaDao().find(fake.id, item.id))
    }

    @Test
    fun failedBookFetchCanBeRetriedWithoutLosingOriginal() = runBlocking {
        val source = entry("old-novel", "source")
        val old = chapter(source, downloaded = true)
        val file = download(source, old)
        var fail = true
        val fake = object : BookSource {
            override val id = "test-novel"
            override val name = "Test Novel"
            override val isWebNovel = true
            override suspend fun chapters(item: BookItem): List<NovelChapter> {
                if (fail) throw IOException("offline")
                return listOf(NovelChapter("Chapter 1", "1"))
            }
            override suspend fun popular(page: Int) = emptyList<BookItem>()
            override suspend fun search(query: String, page: Int) = emptyList<BookItem>()
        }
        val item = BookItem(fake.id, fake.name, "target", title, null, null, null)
        suspend fun migrate() = MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) {
            val result = BookMigrationManager(app.repo) { fake }.migrate(source, item)
            result to result.manga.id
        }
        try {
            migrate()
            error("Offline request should fail")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(file.exists())
        fail = false
        val result = migrate()
        assertTrue(result.manga.favorite)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertFalse(file.exists())
    }

    @Test
    fun missingHistoryTransferPreventsRemoval() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        val old = chapter(source)
        chapter(target)
        app.db.historyDao().upsert(HistoryEntity(chapterId = old.id, lastRead = 123))
        try {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Missing history should prevent cleanup")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertEquals(123L, requireNotNull(app.db.historyDao().forChapter(old.id)).lastRead)
    }

    @Test
    fun downloadQueueRejectsNewWorkDuringMigration() = runBlocking {
        val source = entry("original-source", "source")
        val old = chapter(source)
        app.downloads.withIdleDownloads {
            app.downloads.enqueue(source, listOf(old))
            assertTrue(app.downloads.queueItems.value.none { it.mangaId == source.id })
        }
    }

    @Test
    fun cleanupFailureAfterADeletionCanBeRetried() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        chapter(source, downloaded = true)
        chapter(target)
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "2", name = "Chapter 2", downloaded = true, sourceOrder = 1),
            ChapterEntity(mangaId = target.id, url = "2", name = "Chapter 2", sourceOrder = 1)
        ))
        val files = app.db.chapterDao().getAll(source.id).map { download(source, it) }
        var calls = 0
        val failingCleanup = MigrationCleanup(app) { manga, chapter ->
            calls++
            if (calls == 2) throw IOException("delete failed")
            app.downloads.deleteDownload(manga, chapter)
        }
        try {
            failingCleanup.migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Cleanup should fail")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(target.id)).favorite)
        assertEquals(1, files.count { it.exists() })
        try {
            MigrationCleanup(app).retryCleanup(source, target.id, MigrationDownloads.KEEP)
            error("Cannot switch to keep after deletion starts")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        MigrationCleanup(app).retryCleanup(source, target.id, MigrationDownloads.DELETE)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(files.none { it.exists() })
        assertTrue(app.db.chapterDao().getAll(source.id).none { it.downloaded })
    }

    @Test
    fun pendingCleanupIsDurableAsSoonAsMigrationFavoritesDestination() = runBlocking {
        val source = entry("original-source", "https://old.example/series")
        val destination = entry("destination-source", "https://new.example/series")
        chapter(source)
        val destinationChapter = chapter(destination)
        val target = SManga(destination.url, destination.title)

        MangaMigrationManager(app.repo).migrate(
            from = source,
            target = target,
            targetSourceId = destination.source,
            preparedTarget = MigrationChapterLoader.Snapshot(
                target,
                listOf(SChapter(destinationChapter.url, destinationChapter.name, chapterNumber = 1f))
            )
        )

        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(destination.id)).favorite)
        assertEquals(
            destination.id,
            MigrationCleanup(app).pendingDestination(source, destination.source, target)
        )
    }

    @Test
    fun webNovelMigrationRecordsPendingCleanupBeforeFavoritingDestination() = runBlocking {
        val source = entry("original-source", "https://old.example/series")
        val originalChapter = chapter(source)
        app.db.chapterDao().update(originalChapter.copy(
            name = "Chapter 1", read = true, bookmark = true, lastPageRead = 4
        ))
        val target = BookItem(
            sourceId = "test-web-novel",
            sourceName = "Test novel source",
            id = "https://novel.example/series",
            title = "Migrated novel",
            author = null,
            coverUrl = null,
            epubUrl = null
        )
        val bookSource = object : BookSource {
            override val id = target.sourceId
            override val name = target.sourceName
            override val isWebNovel = true
            override suspend fun popular(page: Int) = emptyList<BookItem>()
            override suspend fun search(query: String, page: Int) = emptyList<BookItem>()
            override suspend fun chapters(item: BookItem) =
                listOf(NovelChapter("Chapter 1", "https://novel.example/chapter/1"))
        }

        val result = BookMigrationManager(app.repo) { bookSource }.migrate(source, target)
        val cleanup = MigrationCleanup(app)

        assertTrue(requireNotNull(app.db.mangaDao().getById(result.manga.id)).favorite)
        val migratedChapter = app.db.chapterDao().getAll(result.manga.id).single()
        assertTrue(migratedChapter.read && migratedChapter.bookmark)
        assertEquals(4, migratedChapter.lastPageRead)
        assertEquals(
            result.manga.id,
            cleanup.pendingDestination(
                source,
                target.sourceId,
                SManga(url = target.id, title = target.title)
            )
        )
    }

    @Test
    fun duplicateDetectionUsesCanonicalSourceIdentity() = runBlocking {
        val original = entry("duplicate-source", "https://example.org/series?utm_source=old")
        val duplicate = entry("duplicate-source", "https://example.org/series", "Duplicate title")

        val pairs = MigrationCleanup(app).duplicatePairs()

        assertTrue(pairs.any {
            setOf(it.original.id, it.duplicate.id) == setOf(original.id, duplicate.id)
        })
    }

    @Test
    fun cancellationAfterADeletionCanBeRetried() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        chapter(source, downloaded = true)
        chapter(target)
        app.db.chapterDao().insertAll(listOf(
            ChapterEntity(mangaId = source.id, url = "2", name = "Chapter 2", downloaded = true, sourceOrder = 1),
            ChapterEntity(mangaId = target.id, url = "2", name = "Chapter 2", sourceOrder = 1)
        ))
        val files = app.db.chapterDao().getAll(source.id).map { download(source, it) }
        var calls = 0
        val cancelledCleanup = MigrationCleanup(app) { manga, chapter ->
            if (++calls == 2) throw CancellationException("cancelled")
            app.downloads.deleteDownload(manga, chapter)
        }
        try {
            cancelledCleanup.migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Cleanup should be cancelled")
        } catch (_: CancellationException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(requireNotNull(app.db.mangaDao().getById(target.id)).favorite)
        assertEquals(1, files.count { it.exists() })
        assertEquals(target.id, MigrationCleanup(app).pendingDestination(source, target.source, SManga(target.url, target.title)))
        MigrationCleanup(app).retryCleanup(source, target.id, MigrationDownloads.DELETE)
        assertFalse(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(files.none { it.exists() })
    }

    @Test
    fun unknownDownloadLocationKeepsOriginalForReview() = runBlocking {
        val source = entry("original-source", "source")
        val target = entry("destination-source", "target")
        chapter(source, downloaded = true)
        chapter(target)
        try {
            MigrationCleanup(app).migrateAndRemove(source, MigrationDownloads.DELETE) { Unit to target.id }
            error("Missing download location should prevent cleanup")
        } catch (_: IOException) { }
        assertTrue(requireNotNull(app.db.mangaDao().getById(source.id)).favorite)
        assertTrue(app.db.chapterDao().getAll(source.id).single().downloaded)
    }
}
