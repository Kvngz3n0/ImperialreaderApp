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
        val sourceHistory = if (options.history) app.db.historyDao().forManga(from.id) else emptyList()
        val historyChapterIds = sourceHistory.mapTo(HashSet()) { it.chapterId }
        val sourceIndexes = oldChapters.indices.filter { hasProgress(it) || oldChapters[it].id in historyChapterIds }
        val chapterTargets = MigrationChapterMatcher.mapProgress(
            oldChapters.map(MigrationChapterMatcher::from),
            targetChapters.map(MigrationChapterMatcher::from),
            sourceIndexes
        )
        val progressTargets = chapterTargets.entries
            .filter { (oldIndex, _) -> hasProgress(oldIndex) }
            .groupBy({ it.value }, { oldChapters[it.key] })
        val copied = chapterTargets.keys.count(::hasProgress)
        val updated = targetChapters.mapIndexed { index, chapter ->
            val matches = if (options.chapters) progressTargets[index].orEmpty() else emptyList()
            if (matches.isEmpty()) chapter else {
                chapter.copy(
                    read = chapter.read || matches.any { it.read },
                    bookmark = chapter.bookmark || matches.any { it.bookmark },
                    lastPageRead = maxOf(chapter.lastPageRead, matches.maxOf { it.lastPageRead })
                )
            }
        }
        val changed = updated.filterIndexed { index, chapter -> chapter != targetChapters[index] }
        val unmatched = oldChapters.indices.count { hasProgress(it) && it !in chapterTargets }
        val chapterTargetsById = chapterTargets.mapKeys { (oldIndex, _) -> oldChapters[oldIndex].id }
            .mapValues { (_, targetIndex) -> updated[targetIndex].id }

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
                val latest = dao.getById(refreshed.id) ?: refreshed
                if (from.favorite && from.id != refreshed.id) {
                    if (!MigrationCleanup.recordPendingBeforeFavorite(app, from, refreshed.id)) {
                        throw java.io.IOException("Could not save cleanup retry information")
                    }
                    pendingRecorded = true
                }
                dao.update(
                    latest.copy(
                        favorite = true,
                        dateAdded = latest.dateAdded.takeIf { it > 0L } ?: from.dateAdded.takeIf { it > 0L }
                            ?: System.currentTimeMillis(),
                        categoryId = if (options.category) {
                            latest.categoryId.takeIf { it != 0L } ?: from.categoryId
                        } else {
                            latest.categoryId
                        },
                        initialized = true,
                        lastUpdate = System.currentTimeMillis()
                    )
                )
                if (options.readerSettings && !app.prefs.sp.contains("reader_mode_${refreshed.id}")) {
                    app.prefs.setReaderModeFor(refreshed.id, app.prefs.readerModeFor(from.id))
                }
                if (options.history) for (history in sourceHistory) {
                    val targetChapterId = chapterTargetsById[history.chapterId] ?: continue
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
        } catch (e: Exception) {
            if (pendingRecorded) MigrationCleanup.clearPendingAfterRolledBackFavorite(app, from.id)
            throw e
        }

        MangaMigrationResult(
            manga = dao.getById(refreshed.id) ?: refreshed,
            copiedChapters = copied,
            unmatchedChapters = unmatched
        )
    }
}
