package com.imperialreader.data.repo

import androidx.room.withTransaction
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class MangaMigrationResult(
    val manga: MangaEntity,
    val copiedChapters: Int,
    val unmatchedChapters: Int
)

data class MangaMigrationOptions(
    val chapters: Boolean = true,
    val category: Boolean = true,
    val history: Boolean = true,
    val readerSettings: Boolean = true
)

class MangaMigrationManager(private val repo: MangaRepository) {

    internal suspend fun migrate(
        from: MangaEntity,
        target: SManga,
        targetSourceId: String,
        combinedMembers: List<CombinedSource.Member>? = null,
        options: MangaMigrationOptions = MangaMigrationOptions(),
        replaceOriginal: Boolean = false,
        preparedTarget: MigrationChapterLoader.Snapshot? = null
    ): MangaMigrationResult = withContext(Dispatchers.IO) {
        val app = com.imperialreader.App.instance
        val dao = app.db.mangaDao()
        val destination = if (preparedTarget != null) {
            app.db.withTransaction {
                val preparedDestination = if (combinedMembers != null) {
                    repo.getOrCreateCombined(from.title, combinedMembers, target.thumbnailUrl)
                } else {
                    repo.getOrCreate(targetSourceId, preparedTarget.details, preserveDownloadPaths = true)
                }
                repo.syncChapters(
                    preparedDestination.id, preparedTarget.chapters, trackUpdates = true, preserveDownloadPaths = true
                )
                preparedDestination
            }
        } else {
            if (combinedMembers != null) {
                repo.getOrCreateCombined(from.title, combinedMembers, target.thumbnailUrl)
            } else {
                repo.getOrCreate(targetSourceId, target, preserveDownloadPaths = true)
            }
        }

        if (preparedTarget == null) {
            repo.refresh(destination, preserveDownloadPaths = true)
        }
        val refreshed = dao.getById(destination.id)
            ?: throw IllegalStateException("Migrated entry disappeared")
        val oldChapters = app.db.chapterDao().getAll(from.id)
        val targetChapters = app.db.chapterDao().getAll(refreshed.id)
        fun hasProgress(index: Int): Boolean = options.chapters && oldChapters[index].let {
            it.read || it.bookmark || it.lastPageRead > 0
        }
        val comparison = MigrationChapterMatcher.compare(
            oldChapters.map(MigrationChapterMatcher::from),
            targetChapters.map(MigrationChapterMatcher::from)
        )
        val byTarget = comparison.pairs.associate { (old, new) -> new to old }
        val copied = comparison.pairs.count { (old, _) -> hasProgress(old) }
        val updated = targetChapters.mapIndexed { index, chapter ->
            val match = byTarget[index]?.let(oldChapters::get)
            if (match == null || !options.chapters) chapter else {
                chapter.copy(
                    read = chapter.read || match.read,
                    bookmark = chapter.bookmark || match.bookmark,
                    lastPageRead = maxOf(chapter.lastPageRead, match.lastPageRead)
                )
            }
        }
        val changed = updated.filterIndexed { index, chapter -> chapter != targetChapters[index] }
        val unmatched = comparison.leftOnly.count(::hasProgress)
        val chapterTargets = comparison.pairs.associate { (old, new) -> oldChapters[old].id to updated[new].id }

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
            val latest = dao.getById(refreshed.id) ?: refreshed
            dao.update(
                latest.copy(
                    favorite = true,
                    dateAdded = latest.dateAdded.takeIf { it > 0L } ?: from.dateAdded.takeIf { it > 0L }
                        ?: System.currentTimeMillis(),
                    categoryId = if (options.category) {
                        if (preparedTarget != null) latest.categoryId.takeIf { it != 0L } ?: from.categoryId
                        else from.categoryId.takeIf { it != 0L } ?: latest.categoryId
                    } else {
                        latest.categoryId
                    },
                    initialized = true,
                    lastUpdate = System.currentTimeMillis()
                )
            )
            if (options.readerSettings &&
                (preparedTarget == null || !app.prefs.sp.contains("reader_mode_${refreshed.id}"))) {
                app.prefs.setReaderModeFor(refreshed.id, app.prefs.readerModeFor(from.id))
            }
            if (options.history) for (history in app.db.historyDao().forManga(from.id)) {
                val targetChapterId = chapterTargets[history.chapterId] ?: continue
                val existing = app.db.historyDao().forChapter(targetChapterId)
                if (existing == null || existing.lastRead < history.lastRead) {
                    app.db.historyDao().upsert(com.imperialreader.data.db.HistoryEntity(
                        id = existing?.id ?: 0,
                        chapterId = targetChapterId,
                        lastRead = history.lastRead
                    ))
                }
            }
            if (replaceOriginal && from.id != refreshed.id) {
                dao.setFavorite(from.id, false, 0L)
            }
        }

        MangaMigrationResult(
            manga = dao.getById(refreshed.id) ?: refreshed,
            copiedChapters = copied,
            unmatchedChapters = unmatched
        )
    }
}
