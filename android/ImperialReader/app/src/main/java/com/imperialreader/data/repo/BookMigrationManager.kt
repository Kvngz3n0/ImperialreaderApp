package com.imperialreader.data.repo

import androidx.room.withTransaction
import com.imperialreader.data.book.BookItem
import com.imperialreader.data.book.BookSource
import com.imperialreader.data.book.BookSources
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import com.imperialreader.util.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

data class BookMigrationResult(val manga: MangaEntity, val copiedChapters: Int, val unmatchedChapters: Int)

class BookMigrationManager(
    private val repo: MangaRepository,
    private val sourceFor: (String) -> BookSource? = BookSources::get
) {
    suspend fun migrate(from: MangaEntity, target: BookItem): BookMigrationResult =
        withContext(Dispatchers.IO) {
            val app = com.imperialreader.App.instance
            val source = sourceFor(target.sourceId)
                ?.takeIf { it.isWebNovel }
                ?: throw IOException("The destination is not a web-novel source")
            val (details, sourceChapters) = try {
                withTimeout(SOURCE_TIMEOUT_MS) {
                    val details = source.details(target)
                    details to source.chapters(details)
                }
            } catch (e: TimeoutCancellationException) {
                throw IOException("${source.name} timed out while loading the chapter list", e)
            }
            if (sourceChapters.isEmpty()) {
                throw IOException("${source.name} returned no chapters; migration was not started")
            }
            if (sourceChapters.any { it.title.isBlank() || it.url.isBlank() }) {
                throw IOException("${source.name} returned invalid chapters; migration was not started")
            }
            val chapters = sourceChapters.asReversed().mapIndexed { index, chapter ->
                SChapter(
                    url = chapter.url,
                    name = chapter.title,
                    chapterNumber = index + 1f
                )
            }
            val dao = app.db.mangaDao()
            val ready = app.db.withTransaction {
                val destination = repo.getOrCreate(
                    source.id,
                    SManga(
                        url = details.id,
                        title = details.title,
                        thumbnailUrl = details.coverUrl,
                        author = details.author,
                        artist = details.artist,
                        description = details.description,
                        genre = details.genre
                    ),
                    preserveDownloadPaths = true
                )
                repo.syncChapters(destination.id, chapters, trackUpdates = true, preserveDownloadPaths = true)
                val latest = dao.getById(destination.id)
                    ?: throw IllegalStateException("Migrated book entry disappeared")
                val updated = latest.copy(
                    title = if (app.db.chapterDao().getAll(latest.id).any { it.downloaded }) {
                        latest.title
                    } else details.title.ifBlank { latest.title },
                    author = details.author ?: latest.author,
                    artist = details.artist ?: latest.artist,
                    description = details.description ?: latest.description,
                    genre = details.genre ?: latest.genre,
                    coverUrl = details.coverUrl ?: latest.coverUrl
                )
                dao.update(updated)
                updated
            }

            val oldChapters = app.db.chapterDao().getAll(from.id)
            val newChapters = app.db.chapterDao().getAll(ready.id)
            val comparison = MigrationChapterMatcher.compare(
                oldChapters.map(MigrationChapterMatcher::from),
                newChapters.map(MigrationChapterMatcher::from)
            )
            val matches = comparison.pairs.associate { (old, new) ->
                oldChapters[old].id to newChapters[new].id
            }
            val oldById = oldChapters.associateBy { it.id }
            val newToOld = matches.entries.associate { (old, new) -> new to old }
            val updated = newChapters.map { chapter ->
                val match = newToOld[chapter.id]?.let(oldById::get) ?: return@map chapter
                chapter.copy(
                    read = chapter.read || match.read,
                    bookmark = chapter.bookmark || match.bookmark,
                    lastPageRead = maxOf(chapter.lastPageRead, match.lastPageRead)
                )
            }
            val changed = updated.filterIndexed { index, chapter -> chapter != newChapters[index] }
            val oldProgress = oldChapters.filter { it.read || it.bookmark || it.lastPageRead > 0 }
            val copied = oldProgress.count { it.id in matches }
            val unmatched = oldProgress.size - copied
            var pendingRecorded = false
            try {
                app.db.withTransaction {
                    for (chapter in changed) {
                        val latestChapter = app.db.chapterDao().getById(chapter.id)
                            ?: throw IllegalStateException("Destination chapter disappeared")
                        app.db.chapterDao().update(latestChapter.copy(
                            read = latestChapter.read || chapter.read,
                            bookmark = latestChapter.bookmark || chapter.bookmark,
                            lastPageRead = maxOf(latestChapter.lastPageRead, chapter.lastPageRead)
                        ))
                    }
                    for (oldHistory in app.db.historyDao().forManga(from.id)) {
                        val historyChapter = matches[oldHistory.chapterId] ?: continue
                        val existingHistory = app.db.historyDao().forChapter(historyChapter)
                        if (existingHistory == null || oldHistory.lastRead > existingHistory.lastRead) {
                            app.db.historyDao().upsert(
                                HistoryEntity(id = existingHistory?.id ?: 0, chapterId = historyChapter, lastRead = oldHistory.lastRead)
                            )
                        }
                    }
                    if (from.favorite && from.id != ready.id) {
                        if (!MigrationCleanup.recordPendingBeforeFavorite(app, from, ready.id)) {
                            throw IOException("Could not save cleanup retry information")
                        }
                        pendingRecorded = true
                    }
                    val latest = dao.getById(ready.id)
                        ?: throw IllegalStateException("Migrated book entry disappeared")
                    dao.update(latest.copy(
                        favorite = true,
                        dateAdded = latest.dateAdded.takeIf { it > 0L }
                            ?: from.dateAdded.takeIf { it > 0L }
                            ?: System.currentTimeMillis(),
                        categoryId = latest.categoryId.takeIf { it != 0L } ?: from.categoryId,
                        initialized = true,
                        lastUpdate = System.currentTimeMillis()
                    ))
                    if (!app.prefs.sp.contains("reader_mode_${ready.id}")) {
                        app.prefs.setReaderModeFor(ready.id, app.prefs.readerModeFor(from.id))
                    }
                }
            } catch (e: Exception) {
                if (pendingRecorded) MigrationCleanup.clearPendingAfterRolledBackFavorite(app, from.id)
                throw e
            }
            BookMigrationResult(dao.getById(ready.id) ?: ready, copied, unmatched)
        }

    private companion object {
        const val SOURCE_TIMEOUT_MS = 90_000L
    }
}
