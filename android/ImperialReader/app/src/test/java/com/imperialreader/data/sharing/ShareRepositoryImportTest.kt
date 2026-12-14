package com.imperialreader.data.sharing

import com.imperialreader.App
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.MangaEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class ShareRepositoryImportTest {
    private lateinit var app: App
    private lateinit var manga: MangaEntity
    private lateinit var chapter: ChapterEntity
    private lateinit var download: File

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication() as App
        app.prefs.storageUri = null
        val source = "share-test-${UUID.randomUUID()}"
        val url = "https://example.test/${UUID.randomUUID()}"
        val mangaId = app.db.mangaDao().insert(
            MangaEntity(
                source = source,
                url = url,
                title = "Existing title",
                favorite = true,
                initialized = true
            )
        )
        manga = requireNotNull(app.db.mangaDao().getById(mangaId))
        app.db.chapterDao().insert(
            ChapterEntity(
                mangaId = manga.id,
                url = "/chapter/1",
                name = "Existing chapter",
                read = true,
                bookmark = true,
                lastPageRead = 12,
                downloaded = true
            )
        )
        chapter = app.db.chapterDao().getAll(manga.id).single()
        app.db.historyDao().upsert(HistoryEntity(chapterId = chapter.id, lastRead = 500L))
        val directory = requireNotNull(app.storage.chapterDir(manga, chapter, create = true))
        download = File(requireNotNull(directory.uri.path), "001.jpg").apply { writeText("keep") }
    }

    @After
    fun tearDown() = runBlocking {
        if (this@ShareRepositoryImportTest::download.isInitialized) download.delete()
        if (this@ShareRepositoryImportTest::manga.isInitialized) {
            app.db.mangaDao().delete(manga.id)
        }
    }

    @Test
    fun mergePreservesExistingProgressBookmarksHistoryAndDownloads() = runBlocking {
        val bundle = ShareBundle(
            entries = listOf(
                SharedEntry(
                    sourceId = manga.source,
                    sourceName = "Fixture",
                    providerId = manga.url,
                    url = manga.url,
                    title = "Incoming title",
                    chapters = listOf(
                        SharedChapter(
                            url = chapter.url,
                            name = "Incoming chapter",
                            read = false,
                            bookmark = false,
                            lastPageRead = 3,
                            lastRead = 100L
                        )
                    )
                )
            )
        )

        val merged = ShareRepository.importBundle(app, bundle, ShareImportOptions())

        assertEquals(1, merged.merged)
        assertEquals("Existing title", app.db.mangaDao().getById(manga.id)?.title)
        val savedChapter = requireNotNull(app.db.chapterDao().getById(chapter.id))
        assertTrue(savedChapter.read)
        assertTrue(savedChapter.bookmark)
        assertEquals(12, savedChapter.lastPageRead)
        assertTrue(savedChapter.downloaded)
        assertEquals(500L, app.db.historyDao().forChapter(chapter.id)?.lastRead)
        assertTrue(download.exists())
    }

    @Test
    fun skipDuplicateDoesNotAlterExistingLibraryEntry() = runBlocking {
        val bundle = ShareBundle(
            entries = listOf(
                SharedEntry(
                    sourceId = manga.source,
                    sourceName = null,
                    providerId = manga.url,
                    url = manga.url,
                    title = "Replacement title",
                    chapters = listOf(
                        SharedChapter(
                            url = chapter.url,
                            name = "Replacement chapter",
                            read = false,
                            bookmark = false,
                            lastPageRead = 0,
                            lastRead = 1L
                        )
                    )
                )
            )
        )

        val result = ShareRepository.importBundle(
            app,
            bundle,
            ShareImportOptions(duplicatePolicy = DuplicatePolicy.SKIP)
        )

        assertEquals(1, result.skipped)
        assertEquals(0, result.added)
        assertEquals("Existing title", app.db.mangaDao().getById(manga.id)?.title)
        assertEquals(500L, app.db.historyDao().forChapter(chapter.id)?.lastRead)
        assertTrue(download.exists())
    }

    @Test
    fun doesNotApplySharedSettingsUnlessExplicitlyEnabled() = runBlocking {
        val preferences = app.prefs.sp
        val originalReaderMode = preferences.getString("reader_mode", null)
        val hadKeepScreenOn = preferences.contains("keep_screen_on")
        val originalKeepScreenOn = preferences.getBoolean("keep_screen_on", false)
        preferences.edit()
            .putString("reader_mode", "2")
            .putBoolean("keep_screen_on", true)
            .commit()
        try {
            ShareRepository.importBundle(
                app,
                ShareBundle(
                    entries = emptyList(),
                    settings = SharedSettings(
                        preferences = mapOf(
                            "reader_mode" to "0",
                            "keep_screen_on" to "false"
                        )
                    )
                ),
                ShareImportOptions(
                    importEntries = false,
                    importCategories = false,
                    applySettings = false
                )
            )

            assertEquals("2", preferences.getString("reader_mode", null))
            assertTrue(preferences.getBoolean("keep_screen_on", false))
        } finally {
            preferences.edit().apply {
                if (originalReaderMode == null) remove("reader_mode")
                else putString("reader_mode", originalReaderMode)
                if (hadKeepScreenOn) putBoolean("keep_screen_on", originalKeepScreenOn)
                else remove("keep_screen_on")
            }.commit()
        }
    }

    @Test
    fun databaseFailureRollsBackEarlierEntryWrites() = runBlocking {
        val trigger = "share_import_fail_${UUID.randomUUID().toString().replace("-", "")}"
        app.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER $trigger BEFORE INSERT ON manga " +
                "WHEN NEW.source = 'share-rollback-fail' " +
                "BEGIN SELECT RAISE(ABORT, 'fixture failure'); END"
        )
        val firstUrl = "https://example.test/rollback-first-${UUID.randomUUID()}"
        try {
            val bundle = ShareBundle(
                entries = listOf(
                    SharedEntry(
                        sourceId = "share-rollback-first",
                        sourceName = null,
                        providerId = firstUrl,
                        url = firstUrl,
                        title = "Must roll back"
                    ),
                    SharedEntry(
                        sourceId = "share-rollback-fail",
                        sourceName = null,
                        providerId = "https://example.test/rollback-fail",
                        url = "https://example.test/rollback-fail",
                        title = "Triggers database error"
                    )
                )
            )

            val failure = runCatching {
                ShareRepository.importBundle(app, bundle, ShareImportOptions())
            }.exceptionOrNull()

            assertTrue(failure != null)
            assertNull(app.db.mangaDao().find("share-rollback-first", firstUrl))
        } finally {
            app.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger")
        }
    }
}
