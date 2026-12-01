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
                    repo.getOrCreate(targetSourceId, preparedTarget.details)
                }
                repo.syncChapters(preparedDestination.id, preparedTarget.chapters, trackUpdates = true)
                preparedDestination
            }
        } else {
            if (combinedMembers != null) {
                repo.getOrCreateCombined(from.title, combinedMembers, target.thumbnailUrl)
            } else {
                repo.getOrCreate(targetSourceId, target)
            }
        }

        if (preparedTarget == null) {
            repo.refresh(destination)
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
        val sourceHistory = if (options.history) app.db.historyDao().latestForManga(from.id) else null
        val historyTarget = sourceHistory?.let { history ->
            val oldIndex = oldChapters.indexOfFirst { it.id == history.chapterId }
            comparison.pairs.firstOrNull { it.first == oldIndex }?.let { updated[it.second].id to history.lastRead }
        }

        app.db.withTransaction {
            if (changed.isNotEmpty()) app.db.chapterDao().updateAll(changed)
            val latest = dao.getById(refreshed.id) ?: refreshed
            dao.update(
                latest.copy(
                    favorite = true,
                    dateAdded = latest.dateAdded.takeIf { it > 0L } ?: from.dateAdded.takeIf { it > 0L }
                        ?: System.currentTimeMillis(),
                    categoryId = if (options.category) {
                        from.categoryId.takeIf { it != 0L } ?: latest.categoryId
                    } else {
                        latest.categoryId
                    },
                    initialized = true,
                    lastUpdate = System.currentTimeMillis()
                )
            )
            if (options.readerSettings) {
                app.prefs.setReaderModeFor(refreshed.id, app.prefs.readerModeFor(from.id))
            }
            if (historyTarget != null) {
                val existing = app.db.historyDao().latestForManga(refreshed.id)
                val selected = if (existing != null && existing.lastRead > historyTarget.second) {
                    existing
                } else {
                    app.db.historyDao().deleteForManga(refreshed.id)
                    com.imperialreader.data.db.HistoryEntity(
                        chapterId = historyTarget.first,
                        lastRead = historyTarget.second
                    )
                }
                app.db.historyDao().upsert(selected)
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
