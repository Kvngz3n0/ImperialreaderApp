package com.imperialreader.data.repo

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.imperialreader.data.db.HistoryEntity
import com.imperialreader.data.db.LOCAL_SOURCE_ID
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.book.BookSources
import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.PawchiveSource
import com.imperialreader.data.source.normalizeTitle
import com.imperialreader.data.storage.LocalScanner
import com.imperialreader.data.update.LibraryRefreshConcurrencyController
import com.imperialreader.util.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

class MangaRepository(private val ctx: Context) {

    private val db get() = ctx.app.db
    private val automaticRefreshMutex = Mutex()

    /** Returns the stored row for a source entry, creating a (non-library) row if needed. */
    suspend fun getOrCreate(sourceId: String, s: SManga, preserveDownloadPaths: Boolean = false): MangaEntity = db.withTransaction {
        val dao = db.mangaDao()
        val existing = dao.find(sourceId, s.url) ?: dao.getBySource(sourceId).firstOrNull {
            MigrationEntryIdentity.matches(sourceId, s, it)
        }
        if (existing != null) {
            val preserveExisting = preserveDownloadPaths && db.chapterDao().getAll(existing.id).any { it.downloaded }
            val updated = existing.copy(
                url = if (preserveExisting) existing.url else s.url,
                title = if (preserveExisting) existing.title else s.title.ifBlank { existing.title },
                author = existing.author ?: s.author,
                artist = existing.artist ?: s.artist,
                description = existing.description ?: s.description,
                genre = existing.genre ?: s.genre,
                status = s.status.takeIf { it != 0 } ?: existing.status,
                coverUrl = s.thumbnailUrl ?: existing.coverUrl
            )
            if (updated != existing) dao.update(updated)
            return@withTransaction updated
        }
        val id = dao.insert(
            MangaEntity(
                source = sourceId, url = s.url, title = s.title, author = s.author, artist = s.artist,
                description = s.description, genre = s.genre, status = s.status, coverUrl = s.thumbnailUrl
            )
        )
        if (id > 0) return@withTransaction dao.getById(id)!!
        dao.getBySource(sourceId).firstOrNull { MigrationEntryIdentity.matches(sourceId, s, it) }
            ?: throw IOException("Could not create or find ${s.title} in ${sourceId}")
    }

    /** Merges source members into an existing combined entry when their identities are compatible. */
    suspend fun getOrCreateCombined(
        title: String, members: List<CombinedSource.Member>, coverUrl: String?
    ): MangaEntity = db.withTransaction {
        val dao = db.mangaDao()
        val incoming = members.distinctBy(MigrationEntryIdentity::memberKey)
        val keys = incoming.mapTo(HashSet(), MigrationEntryIdentity::memberKey)
        val pawchiveKeys = incoming.filter { it.sourceId == PawchiveSource.ID }
            .mapTo(HashSet(), MigrationEntryIdentity::memberKey)
        val titleKey = normalizeTitle(title)
        fun matches(row: MangaEntity): Boolean {
            val existingMembers = CombinedSource.decode(row.url)
            if (existingMembers.any { MigrationEntryIdentity.memberKey(it) in keys }) return true
            val existingPawchiveKeys = existingMembers.filter { it.sourceId == PawchiveSource.ID }
                .mapTo(HashSet(), MigrationEntryIdentity::memberKey)
            return titleKey.isNotBlank() && normalizeTitle(row.title) == titleKey &&
                pawchiveKeys.isEmpty() && existingPawchiveKeys.isEmpty()
        }
        val existing = dao.getCombined().firstOrNull { row ->
            matches(row)
        }
        if (existing != null) {
            val union = (CombinedSource.decode(existing.url) + incoming)
                .distinctBy(MigrationEntryIdentity::memberKey)
            val updated = existing.copy(url = CombinedSource.encode(union), coverUrl = existing.coverUrl ?: coverUrl)
            if (updated != existing) dao.update(updated)
            return@withTransaction updated
        }
        val encoded = CombinedSource.encode(incoming)
        val id = dao.insert(MangaEntity(source = CombinedSource.ID, url = encoded, title = title, coverUrl = coverUrl))
        if (id > 0) return@withTransaction dao.getById(id)!!
        dao.getCombined().firstOrNull(::matches)
            ?: throw IOException("Could not create or find combined entry '$title'")
    }

    /** Library entries with the same title coming from a different source/row. */
    suspend fun findDuplicates(manga: MangaEntity): List<MangaEntity> {
        val key = normalizeTitle(manga.title)
        if (key.isBlank()) return emptyList()
        val pawchiveKeys = pawchiveMemberKeys(manga)
        return db.mangaDao().getFavoritesList().filter {
            val otherKeys = pawchiveMemberKeys(it)
            it.id != manga.id && normalizeTitle(it.title) == key &&
                if (pawchiveKeys.isNotEmpty() || otherKeys.isNotEmpty()) {
                    pawchiveKeys.any(otherKeys::contains)
                } else true
        }
    }

    private fun pawchiveMemberKeys(manga: MangaEntity): Set<String> {
        val members = when (manga.source) {
            PawchiveSource.ID -> listOf(CombinedSource.Member(manga.source, manga.url))
            CombinedSource.ID -> CombinedSource.decode(manga.url).filter { it.sourceId == PawchiveSource.ID }
            else -> emptyList()
        }
        return members.mapTo(HashSet(), MigrationEntryIdentity::memberKey)
    }

    suspend fun toggleFavorite(manga: MangaEntity): Boolean {
        val newState = !manga.favorite
        db.mangaDao().setFavorite(manga.id, newState, if (newState) System.currentTimeMillis() else 0L)
        return newState
    }

    /** Refreshes only an entry's cover, leaving chapter state untouched. */
    suspend fun refreshCover(manga: MangaEntity): Boolean = automaticRefreshMutex.withLock {
        if (manga.source == LOCAL_SOURCE_ID || BookSources.get(manga.source) != null) {
            false
        } else {
            val source = ctx.app.sources.get(manga.source)
                ?: throw IOException("Source '${manga.source}' is not available")
            val details = source.getMangaDetails(
                SManga(
                    url = manga.url,
                    title = manga.title,
                    thumbnailUrl = manga.coverUrl,
                    author = manga.author,
                    artist = manga.artist,
                    description = manga.description,
                    genre = manga.genre,
                    status = manga.status
                )
            )
            val coverUrl = details.thumbnailUrl?.takeIf { it.isNotBlank() }
            if (coverUrl == null || coverUrl == manga.coverUrl) false
            else {
                db.mangaDao().update(manga.copy(coverUrl = coverUrl))
                true
            }
        }
    }

    /** Re-fetches details + chapter list from the source. Returns the number of NEW chapters. */
    suspend fun refresh(manga: MangaEntity, preserveDownloadPaths: Boolean = false): Int =
        refresh(manga, refreshController = null, preserveDownloadPaths = preserveDownloadPaths)

    private suspend fun refresh(
        manga: MangaEntity,
        refreshController: LibraryRefreshConcurrencyController?,
        preserveDownloadPaths: Boolean = false
    ): Int {
        if (manga.source == LOCAL_SOURCE_ID) return 0
        val bookSource = BookSources.get(manga.source)
        if (bookSource?.isWebNovel == true) {
            val item = BookSources.itemFor(manga) ?: throw IOException("Book entry is unavailable")
            val details = runRefreshOperation(refreshController, manga.source, "details") {
                bookSource.details(item)
            }
            val updatedManga = manga.copy(
                author = details.author ?: manga.author,
                artist = details.artist ?: manga.artist,
                description = details.description ?: manga.description,
                genre = details.genre ?: manga.genre,
                coverUrl = details.coverUrl ?: manga.coverUrl,
                initialized = true
            )
            val sourceChapters = runRefreshOperation(refreshController, manga.source, "chapters") {
                bookSource.chapters(details)
            }
            if (sourceChapters.isEmpty()) {
                throw IOException("${bookSource.name} returned no chapters; the existing chapter list was kept")
            }
            if (sourceChapters.any { it.title.isBlank() || it.url.isBlank() }) {
                throw IOException("${bookSource.name} returned invalid chapter entries; the existing chapter list was kept")
            }
            val chapters = sourceChapters
                .asReversed()
                .mapIndexed { index, chapter ->
                    SChapter(
                        url = chapter.url,
                        name = chapter.title,
                        chapterNumber = index + 1f
                    )
                }
            val added = syncChapters(updatedManga.id, chapters, trackUpdates = true, preserveDownloadPaths = preserveDownloadPaths)
                val latest = db.mangaDao().getById(updatedManga.id) ?: updatedManga
                db.mangaDao().update(
                    latest.copy(
                        author = updatedManga.author,
                        artist = updatedManga.artist,
                        description = updatedManga.description,
                        genre = updatedManga.genre,
                        coverUrl = updatedManga.coverUrl,
                        initialized = true,
                        lastUpdate = System.currentTimeMillis()
                )
                )
            return added
        }
        val source = ctx.app.sources.get(manga.source)
            ?: throw IOException("Source '${manga.source}' is not available")
        val input = SManga(
            url = manga.url, title = manga.title, thumbnailUrl = manga.coverUrl, author = manga.author,
            artist = manga.artist, description = manga.description, genre = manga.genre, status = manga.status
        )
        val details = if (refreshController != null && source is CombinedSource) {
            source.getMangaDetailsForLibraryRefresh(input, refreshController)
        } else {
            runRefreshOperation(refreshController, manga.source, "details") {
                source.getMangaDetails(input)
            }
        }
        val updatedManga = manga.copy(
            title = details.title.ifBlank { manga.title },
            author = details.author ?: manga.author,
            artist = details.artist ?: manga.artist,
            description = details.description ?: manga.description,
            genre = details.genre ?: manga.genre,
            status = details.status,
            coverUrl = details.thumbnailUrl ?: manga.coverUrl,
            initialized = true
        )
        val chapters = if (refreshController != null && source is CombinedSource) {
            source.getChaptersForLibraryRefresh(details, refreshController)
        } else {
            runRefreshOperation(refreshController, manga.source, "chapters") {
                source.getChapters(details)
            }
        }
        if (chapters.isEmpty()) {
            throw IOException("${source.name} returned no chapters; the existing chapter list was kept")
        }
        if (chapters.any { it.name.isBlank() || it.url.isBlank() }) {
            throw IOException("${source.name} returned invalid chapter entries; the existing chapter list was kept")
        }
        val added = syncChapters(manga.id, chapters, trackUpdates = true, preserveDownloadPaths = preserveDownloadPaths)
        val latest = db.mangaDao().getById(manga.id) ?: updatedManga
        db.mangaDao().update(
            latest.copy(
                title = if (preserveDownloadPaths && db.chapterDao().getAll(manga.id).any { it.downloaded }) {
                    latest.title
                } else updatedManga.title,
                author = updatedManga.author,
                artist = updatedManga.artist,
                description = updatedManga.description,
                genre = updatedManga.genre,
                status = updatedManga.status,
                coverUrl = updatedManga.coverUrl,
                initialized = true,
                lastUpdate = System.currentTimeMillis()
            )
        )
        return added
    }

    /**
     * Merges a fresh chapter list into the database while keeping read/bookmark/download state.
     * [list] must be ordered newest first.
     */
    suspend fun syncChapters(
        mangaId: Long, list: List<SChapter>, trackUpdates: Boolean, preserveDownloadPaths: Boolean = false
    ): Int {
        return db.withTransaction {
            val chapterDao = db.chapterDao()
            val existing = chapterDao.getAll(mangaId)
            val plan = ChapterSyncPlanner.plan(
                mangaId, existing, list, trackUpdates, System.currentTimeMillis(), preserveDownloadPaths
            )
            if (plan.insert.isNotEmpty()) chapterDao.insertAll(plan.insert)
            if (plan.update.isNotEmpty()) chapterDao.updateMetadata(plan.update)
            if (plan.sourceUrls.isNotEmpty() && db.mangaDao().getById(mangaId)?.source == LOCAL_SOURCE_ID) {
                chapterDao.deleteMissingForManga(mangaId, plan.sourceUrls)
            }
            if (plan.firstSync) 0 else plan.insert.size
        }
    }

    /** Refreshes every online library entry while limiting source requests across nested sources. */
    suspend fun updateLibrary(
        categoryId: Long? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onFailure: (manga: MangaEntity, error: Exception) -> Unit = { manga, error ->
            Log.w(TAG, "Could not update '${manga.title}'", error)
        }
    ): Int = automaticRefreshMutex.withLock {
        coroutineScope {
            val totalStartedAt = System.nanoTime()
            val favorites = libraryRefreshTargets(db.mangaDao().getFavorites(), categoryId)
            val sem = Semaphore(LibraryRefreshConcurrencyController.MAX_CONCURRENT_SOURCE_OPERATIONS)
            val done = AtomicInteger(0)
            val refreshStartedAt = System.nanoTime()
            val newChapters = favorites.map { manga ->
                async {
                    sem.withPermit {
                        val newChapters = try {
                            refresh(manga, ctx.app.libraryRefreshConcurrency)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onFailure(manga, e)
                            0
                        }
                        onProgress(done.incrementAndGet(), favorites.size)
                        newChapters
                    }
                }

            }.awaitAll().sum()
            Log.d(
                TAG,
                "Online library refresh completed in " +
                    "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - refreshStartedAt)}ms " +
                    "(${done.get()}/${favorites.size} entries, $newChapters new chapters)"
            )
            val scanStartedAt = System.nanoTime()
            val scannedLocalEntries = if (categoryId == null) LocalScanner(ctx).scan() else 0
            Log.d(
                TAG,
                "Local scan completed in ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - scanStartedAt)}ms " +
                    "($scannedLocalEntries entries)"
            )
            Log.d(
                TAG,
                "Library refresh completed in " +
                    "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - totalStartedAt)}ms"
            )
            newChapters
        }
    }

    private suspend fun <T> runRefreshOperation(
        refreshController: LibraryRefreshConcurrencyController?,
        sourceId: String,
        operation: String,
        block: suspend () -> T
    ): T = if (refreshController == null) {
        block()
    } else {
        refreshController.withSourcePermit(sourceId, operation, block)
    }

    suspend fun recordHistory(chapterId: Long) {
        if (ctx.app.prefs.incognito) return
        db.withTransaction {
            val mangaId = db.chapterDao().getById(chapterId)?.mangaId ?: return@withTransaction
            val history = db.historyDao()
            if (history.latestForManga(mangaId)?.chapterId != chapterId) {
                history.deleteForManga(mangaId)
            }
            history.upsert(HistoryEntity(chapterId = chapterId, lastRead = System.currentTimeMillis()))
        }
    }

    private companion object {
        const val TAG = "MangaRepository"
    }
}

internal fun libraryRefreshTargets(
    favorites: List<MangaEntity>,
    categoryId: Long?
): List<MangaEntity> = favorites.filter {
    it.source != LOCAL_SOURCE_ID && (categoryId == null || it.categoryId == categoryId)
}
