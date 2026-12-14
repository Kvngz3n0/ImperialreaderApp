package com.imperialreader.data.sharing

import com.imperialreader.App
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.db.LOCAL_SOURCE_ID
import com.imperialreader.ui.reader.ChapterLoader
import com.imperialreader.ui.reader.LoadedChapter
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.io.IOException
import java.security.MessageDigest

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

    @Test
    fun transfersOnlineDownloadIntoConfiguredRootRegistersAndOpensIt() = runBlocking {
            val source = "transfer-online-${UUID.randomUUID()}"
            val url = "https://example.test/transfer/${UUID.randomUUID()}"
            val mangaId = app.db.mangaDao().insert(
                MangaEntity(source = source, url = url, title = "Online transfer", favorite = true, initialized = true)
            )
            val senderManga = requireNotNull(app.db.mangaDao().getById(mangaId))
            app.db.chapterDao().insert(
                ChapterEntity(mangaId = mangaId, url = "/chapter/large", name = "Chapter 1", downloaded = true)
            )
            val senderChapter = app.db.chapterDao().getAll(mangaId).single()
            val senderDirectory = requireNotNull(app.storage.chapterDir(senderManga, senderChapter, create = true))
            val expectedBytes = ByteArray(4096) { (it * 29).toByte() }
            File(requireNotNull(senderDirectory.uri.path), "001.png").writeBytes(expectedBytes)
            val bundle = ShareBundle(
                entries = listOf(
                    SharedEntry(
                        sourceId = source,
                        sourceName = "Fixture",
                        providerId = url,
                        url = url,
                        title = senderManga.title,
                        chapters = listOf(SharedChapter(senderChapter.url, senderChapter.name))
                    )
                )
            )
            val packageFile = SharePackageManager.create(app, bundle, includeDownloadedContent = true)
            val destination = createTempDir(prefix = "share-destination-")
            val root = DocumentFile.fromFile(destination)
            try {
                SharePackageManager.read(packageFile, File(app.cacheDir, "online-extracted-${System.nanoTime()}")).use { archive ->
                    assertEquals(1, archive.bundle.media.size)
                    assertEquals(expectedBytes.toList(), archive.mediaFiles.values.single().readBytes().toList())
                    val result = ShareRepository.importBundleWithRoot(
                        app,
                        archive.bundle,
                        ShareImportOptions(importDownloadedContent = true),
                        archive.mediaFiles,
                        root
                    )
                    assertEquals(1, result.downloadedChapters)
                    assertTrue(result.downloadWarnings.isEmpty())
                }

                val savedManga = requireNotNull(app.db.mangaDao().find(source, url))
                val savedChapter = app.db.chapterDao().getAll(savedManga.id).single()
                assertTrue(savedChapter.downloaded)
                val savedDirectory = requireNotNull(app.storage.chapterDir(root, savedManga, savedChapter))
                val savedFile = File(requireNotNull(savedDirectory.uri.path), "001.png")
                assertTrue(savedFile.exists())
                assertEquals(expectedBytes.toList(), savedFile.readBytes().toList())
                val loaded = ChapterLoader.loadFromStorageRoot(app, savedManga, savedChapter, root)
                assertTrue(loaded is LoadedChapter.Images)
                assertEquals(1, (loaded as LoadedChapter.Images).pages.size)
            } finally {
                packageFile.delete()
                destination.deleteRecursively()
                app.db.mangaDao().delete(mangaId)
                File(requireNotNull(senderDirectory.uri.path)).deleteRecursively()
            }
        }

        @Test
        fun transfersLocalEntryAndPreservesNestedPagesForTheLocalReader() = runBlocking {
            val mangaName = "Local transfer ${UUID.randomUUID()}"
            val sourceManga = MangaEntity(
                source = LOCAL_SOURCE_ID,
                url = mangaName,
                title = mangaName,
                favorite = true,
                initialized = true
            )
            val mangaId = app.db.mangaDao().insert(sourceManga)
            app.db.chapterDao().insert(
                ChapterEntity(mangaId = mangaId, url = "Chapter 1", name = "Chapter 1")
            )
            val senderChapter = app.db.chapterDao().getAll(mangaId).single()
            val localRoot = app.storage.localDir()!!
            val senderEntryDir = app.storage.findOrCreateDir(localRoot, mangaName)!!
            val senderChapterDir = app.storage.findOrCreateDir(senderEntryDir, senderChapter.url)!!
            val nested = app.storage.findOrCreateDir(senderChapterDir, "volume-1")!!
            val expectedBytes = byteArrayOf(9, 8, 7, 6, 5)
            File(requireNotNull(nested.uri.path), "001.jpg").writeBytes(expectedBytes)
            val bundle = ShareBundle(
                entries = listOf(
                    SharedEntry(
                        sourceId = LOCAL_SOURCE_ID,
                        sourceName = "Local",
                        providerId = mangaName,
                        url = mangaName,
                        title = mangaName,
                        chapters = listOf(SharedChapter(senderChapter.url, senderChapter.name))
                    )
                )
            )
            val packageFile = SharePackageManager.create(app, bundle, includeDownloadedContent = true)
            val destination = createTempDir(prefix = "share-local-destination-")
            val root = DocumentFile.fromFile(destination)
            try {
                SharePackageManager.read(packageFile, File(app.cacheDir, "local-extracted-${System.nanoTime()}")).use { archive ->
                    assertTrue(archive.bundle.entries.single().chapters.single().localDirectory)
                    assertEquals(1, archive.bundle.media.size)
                    val result = ShareRepository.importBundleWithRoot(
                        app,
                        archive.bundle,
                        ShareImportOptions(importDownloadedContent = true),
                        archive.mediaFiles,
                        root
                    )
                    assertEquals(1, result.downloadedChapters)
                    assertTrue(result.downloadWarnings.isEmpty())
                }

                val importedManga = requireNotNull(app.db.mangaDao().find(LOCAL_SOURCE_ID, mangaName))
                val importedChapter = app.db.chapterDao().getAll(importedManga.id).single()
                assertTrue(importedChapter.downloaded)
                val importedFile = File(
                    requireNotNull(app.storage.localChapterFile(root, importedManga, importedChapter)!!
                        .findFile("volume-1")!!.findFile("001.jpg")!!.uri.path)
                )
                assertEquals(expectedBytes.toList(), importedFile.readBytes().toList())
                val loaded = ChapterLoader.loadFromStorageRoot(app, importedManga, importedChapter, root)
                assertTrue(loaded is LoadedChapter.Images)
                assertEquals(1, (loaded as LoadedChapter.Images).pages.size)
            } finally {
                packageFile.delete()
                destination.deleteRecursively()
                app.db.mangaDao().delete(mangaId)
                File(requireNotNull(senderEntryDir.uri.path)).deleteRecursively()
            }
        }

    @Test
    fun refusesDownloadImportWithoutConfiguredDestination() = runBlocking {
        val source = "transfer-missing-root-${UUID.randomUUID()}"
        val url = "https://example.test/${UUID.randomUUID()}"
        val path = "media/entry/chapter/0_page.bin"
        val file = File(app.cacheDir, "incoming-${UUID.randomUUID()}.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val checksum = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        val bundle = ShareBundle(
            entries = listOf(
                SharedEntry(
                    sourceId = source,
                    sourceName = null,
                    providerId = url,
                    url = url,
                    title = "Needs destination",
                    chapters = listOf(SharedChapter("/chapter/1", "Chapter 1", downloadedFiles = listOf(path)))
                )
            ),
            media = listOf(SharedMedia(path, "$source\u0000$url", "/chapter/1", file.length(), checksum))
        )
        try {
            val error = assertThrows(IOException::class.java) {
                runBlocking {
                    ShareRepository.importBundle(
                        app,
                        bundle,
                        ShareImportOptions(importDownloadedContent = true),
                        mapOf(path to file)
                    )
                }
            }
            assertTrue(error.message!!.contains("Choose a storage folder"))
            assertNull(app.db.mangaDao().find(source, url))
            app.prefs.storageUri = "content://missing.share.provider/tree/storage"
            val inaccessible = runCatching {
                ShareRepository.importBundle(
                    app,
                    bundle,
                    ShareImportOptions(importDownloadedContent = true),
                    mapOf(path to file)
                )
            }.exceptionOrNull()
            assertTrue(inaccessible is IOException)
            assertTrue(inaccessible!!.message!!.contains("configured storage folder"))
            assertNull(app.db.mangaDao().find(source, url))
        } finally {
            app.prefs.storageUri = null
            file.delete()
        }
    }

    @Test
    fun doesNotOverwriteDifferentExistingDownload() = runBlocking {
        val source = "transfer-conflict-${UUID.randomUUID()}"
        val url = "https://example.test/${UUID.randomUUID()}"
        val mangaId = app.db.mangaDao().insert(
            MangaEntity(source = source, url = url, title = "Conflict", favorite = true, initialized = true)
        )
        val manga = requireNotNull(app.db.mangaDao().getById(mangaId))
        app.db.chapterDao().insert(
            ChapterEntity(mangaId = mangaId, url = "/chapter/1", name = "Chapter 1")
        )
        val chapter = app.db.chapterDao().getAll(mangaId).single()
        val destination = createTempDir(prefix = "share-conflict-destination-")
        val root = DocumentFile.fromFile(destination)
        val targetDirectory = requireNotNull(app.storage.chapterDir(root, manga, chapter))
        val originalBytes = byteArrayOf(4, 3, 2, 1)
        File(requireNotNull(targetDirectory.uri.path), "001.png").writeBytes(originalBytes)
        val mediaPath = "media/entry/chapter/0_001.png"
        val incomingFile = File(app.cacheDir, "conflict-${UUID.randomUUID()}.bin")
            .apply { writeBytes(byteArrayOf(1, 1, 1, 1)) }
        val checksum = MessageDigest.getInstance("SHA-256").digest(incomingFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        val entry = SharedEntry(
            sourceId = source,
            sourceName = null,
            providerId = url,
            url = url,
            title = manga.title,
            chapters = listOf(SharedChapter(chapter.url, chapter.name, downloadedFiles = listOf(mediaPath)))
        )
        val bundle = ShareBundle(
            entries = listOf(entry),
            media = listOf(SharedMedia(mediaPath, entry.stableId, chapter.url, incomingFile.length(), checksum))
        )
        try {
            val result = ShareRepository.importBundleWithRoot(
                app,
                bundle,
                ShareImportOptions(importDownloadedContent = true),
                mapOf(mediaPath to incomingFile),
                root
            )
            assertEquals(1, result.downloadWarnings.size)
            assertTrue(result.downloadWarnings.single().contains("existing content was kept"))
            assertEquals(originalBytes.toList(), File(requireNotNull(targetDirectory.uri.path), "001.png").readBytes().toList())
            assertFalse(requireNotNull(app.db.chapterDao().getById(chapter.id)).downloaded)
        } finally {
            incomingFile.delete()
            destination.deleteRecursively()
            app.db.mangaDao().delete(mangaId)
        }
    }
}
