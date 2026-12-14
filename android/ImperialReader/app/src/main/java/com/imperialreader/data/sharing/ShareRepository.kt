package com.imperialreader.data.sharing

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.core.content.edit
import androidx.room.withTransaction
import com.imperialreader.data.book.BookItem
import com.imperialreader.data.book.BookSources
import com.imperialreader.data.db.CategoryEntity
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.db.LOCAL_SOURCE_ID
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.Source
import com.imperialreader.ui.theme.AppColorScheme
import com.imperialreader.ui.theme.AppThemeManager
import com.imperialreader.ui.theme.AppThemeMode
import com.imperialreader.util.app
import java.io.IOException
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ShareOptions(
    val includeProgress: Boolean = true,
    val includeBookmarks: Boolean = true,
    val includeHistory: Boolean = true,
    val includeSettings: Boolean = false,
    val includeDownloadedContent: Boolean = false
)

enum class DuplicatePolicy { SKIP, MERGE_PROGRESS, UPDATE_METADATA }

data class ShareImportOptions(
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.MERGE_PROGRESS,
    val importEntries: Boolean = true,
    val importCategories: Boolean = true,
    val importProgress: Boolean = true,
    val importBookmarks: Boolean = true,
    val importHistory: Boolean = true,
    val applySettings: Boolean = false,
    val importDownloadedContent: Boolean = false
)

data class ShareImportResult(
    val added: Int,
    val merged: Int,
    val skipped: Int,
    val downloadedChapters: Int = 0,
    val downloadWarnings: List<String> = emptyList()
)

object ShareRepository {

    suspend fun createBundle(
        context: Context,
        mangaIds: Set<Long>,
        options: ShareOptions = ShareOptions()
    ): ShareBundle {
        require(mangaIds.size <= SharePayloadCodec.MAX_ENTRIES) { "Too many entries selected" }
        val app = context.app
        val categories = app.db.categoryDao().getAll()
        val categoryById = categories.associateBy { it.id }
        val entries = mangaIds.mapNotNull { id ->
            val manga = app.db.mangaDao().getById(id) ?: return@mapNotNull null
            val chapters = app.db.chapterDao().getAll(id)
            val historyByChapter = if (options.includeHistory) {
                app.db.historyDao().forManga(id).associate { it.chapterId to it.lastRead }
            } else {
                emptyMap()
            }
            val source = app.sources.get(manga.source)
            SharedEntry(
                sourceId = manga.source,
                sourceName = source?.name ?: BookSources.get(manga.source)?.name,
                providerId = manga.url,
                url = manga.url,
                title = manga.title,
                contentType = contentType(manga.source, source),
                author = manga.author,
                artist = manga.artist,
                description = manga.description,
                genre = manga.genre,
                status = manga.status,
                coverUrl = manga.coverUrl,
                categoryName = categoryById[manga.categoryId]?.name,
                chapters = chapters.map { chapter ->
                    SharedChapter(
                        url = chapter.url,
                        name = chapter.name,
                        chapterNumber = chapter.chapterNumber,
                        sourceOrder = chapter.sourceOrder,
                        read = options.includeProgress && chapter.read,
                        bookmark = options.includeBookmarks && chapter.bookmark,
                        lastPageRead = if (options.includeProgress) chapter.lastPageRead.coerceAtLeast(0) else 0,
                        lastRead = historyByChapter[chapter.id],
                        downloadedFiles = emptyList()
                    )
                }
            )
        }
        val usedCategories = entries.mapNotNull { it.categoryName }.toSet()
        val sharedCategories = categories.filter { it.name in usedCategories }.map {
            SharedCategory(
                name = it.name,
                sortOrder = it.sortOrder,
                nameColor = it.nameColor,
                nameFont = it.nameFont,
                nameWeight = it.nameWeight,
                nameItalic = it.nameItalic
            )
        }
        return ShareBundle(
            entries = entries,
            categories = sharedCategories,
            settings = if (options.includeSettings) exportSettings(context) else null
        )
    }

    fun fromBook(item: BookItem): SharedEntry =
        SharedEntry(
            sourceId = item.sourceId,
            sourceName = item.sourceName,
            providerId = item.id,
            url = item.id,
            title = item.title,
            contentType = when {
                BookSources.get(item.sourceId)?.isWebNovel == true -> "web-novel"
                item.pdfUrl != null -> "pdf"
                else -> "epub"
            },
            author = item.author,
            artist = item.artist,
            description = item.description,
            genre = item.genre,
            coverUrl = item.coverUrl
        )

    fun fromCatalog(source: Source, manga: SManga): SharedEntry =
        SharedEntry(
            sourceId = source.id,
            sourceName = source.name,
            providerId = manga.url,
            url = manga.url,
            title = manga.title,
            contentType = contentType(source.id, source),
            author = manga.author,
            artist = manga.artist,
            description = manga.description,
            genre = manga.genre,
            status = manga.status,
            coverUrl = manga.thumbnailUrl
        )

    suspend fun importBundle(
        context: Context,
        bundle: ShareBundle,
        options: ShareImportOptions,
        mediaFiles: Map<String, File> = emptyMap()
    ): ShareImportResult = importBundleWithRoot(context, bundle, options, mediaFiles, null)

    internal suspend fun importBundleWithRoot(
        context: Context,
        bundle: ShareBundle,
        options: ShareImportOptions,
        mediaFiles: Map<String, File>,
        destinationRoot: DocumentFile?
    ): ShareImportResult {
        if (bundle.formatVersion != SharePayloadCodec.FORMAT_VERSION) {
            throw IOException("Unsupported share format version")
        }
        if (options.importDownloadedContent &&
            bundle.entries.any { entry ->
                entry.chapters.any { chapter -> chapter.downloadedFiles.any { it !in mediaFiles } }
            }
        ) throw IOException("Downloaded content is missing from this share")
        val app = context.app
        val importRoot = if (options.importDownloadedContent && bundle.media.isNotEmpty()) {
            destinationRoot ?: app.storage.requireConfiguredRoot()
        } else {
            destinationRoot
        }
        var added = 0
        var merged = 0
        var skipped = 0
        val pendingDownloads = mutableListOf<Pair<Long, SharedChapter>>()
        app.db.withTransaction {
            val categoryIds = mutableMapOf<String, Long>()
            val existingCategories = app.db.categoryDao().getAll()
            existingCategories.forEach { categoryIds[categoryKey(it.name)] = it.id }
            if (options.importCategories) {
                bundle.categories.forEach { incoming ->
                    val key = categoryKey(incoming.name)
                    if (key.isNotBlank() && key !in categoryIds) {
                        val id = app.db.categoryDao().insert(
                            CategoryEntity(
                                name = incoming.name.take(200),
                                sortOrder = incoming.sortOrder,
                                nameColor = incoming.nameColor,
                                nameFont = incoming.nameFont.takeIf { it in VALID_CATEGORY_FONTS } ?: "system",
                                nameWeight = incoming.nameWeight.takeIf { it in setOf(400, 500, 700) } ?: 400,
                                nameItalic = incoming.nameItalic
                            )
                        )
                        categoryIds[key] = id
                    }
                }
            }

            if (options.importEntries) bundle.entries.forEach { incoming ->
                val existing = app.db.mangaDao().find(incoming.sourceId, incoming.url)
                if (existing != null && options.duplicatePolicy == DuplicatePolicy.SKIP) {
                    skipped++
                    return@forEach
                }
                val categoryId = incoming.categoryName?.let { categoryIds[categoryKey(it)] } ?: 0L
                val mangaId: Long
                if (existing == null) {
                    val id = app.db.mangaDao().insert(
                        MangaEntity(
                            source = incoming.sourceId,
                            url = incoming.url,
                            title = incoming.title,
                            author = incoming.author,
                            artist = incoming.artist,
                            description = incoming.description,
                            genre = incoming.genre,
                            status = incoming.status,
                            coverUrl = incoming.coverUrl,
                            favorite = true,
                            dateAdded = System.currentTimeMillis(),
                            initialized = true,
                            categoryId = categoryId
                        )
                    )
                    mangaId = if (id > 0) id else app.db.mangaDao().find(incoming.sourceId, incoming.url)?.id
                        ?: throw IOException("Could not import ${incoming.title}")
                    added++
                } else {
                    mangaId = existing.id
                    val updateMetadata = options.duplicatePolicy == DuplicatePolicy.UPDATE_METADATA
                    app.db.mangaDao().update(
                        existing.copy(
                            title = if (updateMetadata) incoming.title else existing.title,
                            author = incoming.author ?: existing.author,
                            artist = incoming.artist ?: existing.artist,
                            description = incoming.description ?: existing.description,
                            genre = incoming.genre ?: existing.genre,
                            status = incoming.status.takeIf { it != 0 } ?: existing.status,
                            coverUrl = incoming.coverUrl ?: existing.coverUrl,
                            favorite = true,
                            categoryId = if (updateMetadata || existing.categoryId == 0L) categoryId else existing.categoryId
                        )
                    )
                    merged++
                }

                val chaptersByUrl = app.db.chapterDao().getAll(mangaId).associateBy { it.url }.toMutableMap()
                incoming.chapters.forEach { shared ->
                    val old = chaptersByUrl[shared.url]
                    var targetChapterId = old?.id
                    if (old == null) {
                        val inserted = app.db.chapterDao().insert(
                            ChapterEntity(
                                mangaId = mangaId,
                                url = shared.url,
                                name = shared.name,
                                chapterNumber = shared.chapterNumber,
                                sourceOrder = shared.sourceOrder,
                                read = options.importProgress && shared.read,
                                bookmark = options.importBookmarks && shared.bookmark,
                                lastPageRead = if (options.importProgress) shared.lastPageRead.coerceAtLeast(0) else 0,
                                downloaded = false
                            )
                        )
                        targetChapterId = if (inserted > 0) inserted
                        else app.db.chapterDao().find(mangaId, shared.url)?.id
                        targetChapterId?.let { id ->
                            app.db.chapterDao().getById(id)?.let { chaptersByUrl[shared.url] = it }
                        }
                    } else {
                        val updateMetadata = options.duplicatePolicy == DuplicatePolicy.UPDATE_METADATA
                        val updated = old.copy(
                            name = if (updateMetadata) shared.name else old.name,
                            chapterNumber = shared.chapterNumber.takeIf { it >= 0f } ?: old.chapterNumber,
                            sourceOrder = if (updateMetadata) shared.sourceOrder else old.sourceOrder,
                            read = old.read || (options.importProgress && shared.read),
                            bookmark = old.bookmark || (options.importBookmarks && shared.bookmark),
                            lastPageRead = if (options.importProgress) maxOf(old.lastPageRead, shared.lastPageRead) else old.lastPageRead
                        )
                        if (updated != old) app.db.chapterDao().update(updated)
                    }
                    if (options.importHistory && shared.lastRead != null && targetChapterId != null) {
                        val current = app.db.historyDao().forChapter(targetChapterId)
                        if (current == null || shared.lastRead > current.lastRead) {
                            app.db.historyDao().upsert(HistoryEntity(chapterId = targetChapterId, lastRead = shared.lastRead))
                        }
                    }
                    if (options.importDownloadedContent && targetChapterId != null &&
                        shared.downloadedFiles.any { it in mediaFiles }
                    ) {
                        pendingDownloads += mangaId to shared.copy(
                            downloadedFiles = shared.downloadedFiles.filter { it in mediaFiles }
                        )
                    }
                }
            }
        }
        if (options.applySettings) bundle.settings?.let { importSettings(context, it) }
        var downloaded = 0
        val warnings = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            pendingDownloads.forEach { (mangaId, chapterData) ->
                val created = mutableListOf<DocumentFile>()
                try {
                    val manga = app.db.mangaDao().getById(mangaId)
                        ?: throw IOException("Imported entry was removed")
                    val chapter = app.db.chapterDao().getAll(mangaId)
                        .firstOrNull { it.url == chapterData.url }
                        ?: throw IOException("Imported chapter was not saved")
                    val directory = if (manga.source == LOCAL_SOURCE_ID) {
                        if (!isSafeLocalName(manga.url) || !isSafeLocalName(chapter.url)) {
                            throw IOException("Unsafe local content path")
                        }
                        val root = importRoot ?: throw IOException("Configured storage folder is unavailable")
                        val localDir = app.storage.requireLocalDir(root)
                        val mangaDirectory = app.storage.findOrCreateDir(localDir, manga.url)
                            ?: throw IOException("Could not create local entry folder")
                        if (chapterData.localDirectory) {
                            app.storage.findOrCreateDir(mangaDirectory, chapter.url)
                                ?: throw IOException("Could not create local chapter folder")
                        } else {
                            if (chapterData.downloadedFiles.size != 1) {
                                throw IOException("A local file chapter must contain exactly one file")
                            }
                            mangaDirectory
                        }
                    } else {
                        val root = importRoot ?: throw IOException("Configured storage folder is unavailable")
                        app.storage.chapterDir(root, manga, chapter)
                    }
                    chapterData.downloadedFiles.forEach pathLoop@{ path ->
                        val file = mediaFiles[path] ?: throw IOException("Package is missing a downloaded file")
                        val metadata = bundle.media.firstOrNull { it.path == path }
                            ?: throw IOException("Package is missing media metadata")
                        if (file.length() != metadata.size || !constantTimeEquals(hash(file), metadata.sha256)) {
                            throw IOException("Downloaded file integrity check failed")
                        }
                        val relativeLocalPath = if (manga.source == LOCAL_SOURCE_ID && chapterData.localDirectory) {
                            localMediaRelativePath(path)
                        } else null
                        val targetDirectory = if (relativeLocalPath != null) {
                            val segments = relativeLocalPath.split('/')
                            segments.dropLast(1).fold(directory) { parent, segment ->
                                app.storage.findOrCreateDir(parent, segment)
                                    ?: throw IOException("Could not create local chapter subfolder")
                            }
                        } else {
                            directory
                        }
                        val name = if (manga.source == LOCAL_SOURCE_ID && !chapterData.localDirectory) {
                            chapter.url
                        } else if (relativeLocalPath != null) {
                            relativeLocalPath.substringAfterLast('/')
                        } else {
                            path.substringAfterLast('/').substringAfter('_')
                                .takeIf { it.isNotBlank() } ?: "download.bin"
                        }
                        if (!isSafeLocalName(name)) {
                            throw IOException("Downloaded content contains an unsafe file name")
                        }
                        val existingFile = targetDirectory.findFile(name)
                        if (existingFile != null) {
                            if (existingFile.isDirectory ||
                                !constantTimeEquals(hash(context, existingFile), metadata.sha256)
                            ) {
                                throw IOException("A different file already exists at the destination; existing content was kept")
                            }
                            return@pathLoop
                        }
                        val mime = when (name.substringAfterLast('.', "").lowercase()) {
                            "jpg", "jpeg" -> "image/jpeg"
                            "png" -> "image/png"
                            "webp" -> "image/webp"
                            "gif" -> "image/gif"
                            else -> "application/octet-stream"
                        }
                        val destination = targetDirectory.createFile(mime, name)
                            ?: throw IOException("Could not create downloaded file")
                        created += destination
                        val output = context.contentResolver.openOutputStream(destination.uri, "w")
                            ?: throw IOException("Could not write downloaded file")
                        output.use { out -> FileInputStream(file).use { it.copyTo(out) } }
                    }
                    app.db.chapterDao().setDownloaded(chapter.id, true)
                    downloaded++
                } catch (e: CancellationException) {
                    created.forEach { it.delete() }
                    throw e
                } catch (e: Exception) {
                    created.forEach { it.delete() }
                    warnings += "${chapterData.name}: ${e.message ?: "downloaded content was not restored"}"
                }
            }
        }
        return ShareImportResult(added, merged, skipped, downloaded, warnings)
    }

    private fun localMediaRelativePath(path: String): String {
        val segments = path.split('/')
        if (segments.size < 4 || segments[0] != "media") {
            throw IOException("Downloaded local content has an invalid package path")
        }
        val indexed = segments[3]
        val relative = when {
            segments.size > 4 && indexed.toIntOrNull() != null -> segments.drop(4)
            indexed.matches(Regex("""\d+_.+""")) ->
                listOf(indexed.substringAfter('_')) + segments.drop(4)
            else -> throw IOException("Downloaded local content has an invalid package path")
        }
        if (relative.isEmpty() || relative.any { !isSafeLocalName(it) }) {
            throw IOException("Downloaded local content has an unsafe path")
        }
        return relative.joinToString("/")
    }

    private fun hash(context: Context, file: DocumentFile): String {
        val input = context.contentResolver.openInputStream(file.uri)
            ?: throw IOException("Could not verify an existing destination file")
        val digest = MessageDigest.getInstance("SHA-256")
        input.use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun exportSettings(context: Context): SharedSettings {
        return SharedSettings(
            themeMode = AppThemeManager.currentMode(context).name,
            colorScheme = AppThemeManager.currentScheme(context).name,
            preferences = JSONObjectBridge.encode(context.app.prefs.sp.all)
        )
    }

    private fun importSettings(context: Context, settings: SharedSettings) {
        settings.themeMode?.let { name ->
            AppThemeMode.entries.firstOrNull { it.name == name }?.let { AppThemeManager.setMode(context, it) }
        }
        settings.colorScheme?.let { name ->
            AppColorScheme.entries.firstOrNull { it.name == name }?.let { AppThemeManager.setScheme(context, it) }
        }
        context.app.prefs.sp.edit {
            settings.preferences.forEach { (key, value) ->
                when (key) {
                    "reader_mode" -> value.toIntOrNull()?.takeIf { it in 0..2 }?.let { putString(key, it.toString()) }
                    "library_columns" -> value.toIntOrNull()?.takeIf { it in 1..8 }?.let { putString(key, it.toString()) }
                    "library_transition_style" -> value.takeIf { it in setOf("fade", "cascade") }?.let { putString(key, it) }
                    "keep_screen_on", "fullscreen", "tap_navigation", "volume_keys",
                    "skip_duplicate_chapters_and_gaidens", "library_transitions_enabled", "search_combine",
                    "show_browse_entry_count" ->
                        value.toBooleanStrictOrNull()?.let { putBoolean(key, it) }
                }
            }
        }
    }

    private fun contentType(sourceId: String, source: Source?): String {
        val book = BookSources.get(sourceId)
        if (book != null) return if (book.isWebNovel) "web-novel" else "book"
        if (source?.isAnime == true) return "anime"
        val id = sourceId.lowercase()
        return when {
            "manhwa" in id -> "manhwa"
            "manhua" in id -> "manhua"
            "comic" in id -> "comic"
            else -> "manga"
        }
    }

    private fun categoryKey(name: String): String = name.trim().lowercase()

    private fun isSafeLocalName(name: String): Boolean =
        name.isNotBlank() && name.length <= 255 && name != "." && name != ".." &&
            !name.contains('/') && !name.contains('\\') && name.none { it.code < 0x20 }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    private val VALID_CATEGORY_FONTS = setOf("system", "sans", "serif", "mono", "rounded", "modern", "elegant", "display")

    private object JSONObjectBridge {
        fun encode(values: Map<String, *>): Map<String, String> {
            val allowed = setOf(
                "reader_mode", "keep_screen_on", "fullscreen", "tap_navigation", "volume_keys",
                "skip_duplicate_chapters_and_gaidens", "library_columns", "library_transitions_enabled",
                "library_transition_style", "search_combine", "show_browse_entry_count"
            )
            return values.filterKeys { it in allowed }.mapNotNull { (key, value) ->
                when (value) {
                    is String, is Boolean, is Int, is Long -> key to value.toString()
                    else -> null
                }
            }.toMap()
        }
    }
}
