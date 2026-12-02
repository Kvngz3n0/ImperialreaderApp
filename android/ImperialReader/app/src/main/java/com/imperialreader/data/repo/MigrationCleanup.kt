package com.imperialreader.data.repo

import android.content.Context
import androidx.room.withTransaction
import com.imperialreader.App
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.SManga
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import java.io.IOException

internal enum class MigrationDownloads { DELETE, KEEP }

internal class MigrationCleanupException(val destinationId: Long, cause: Exception) :
    IOException("Destination saved, but cleanup is incomplete: ${cause.message}", cause)

internal class IncompleteMigrationException(message: String) : IOException(message)

internal class MigrationCleanup(
    private val app: App,
    private val deleteDownload: suspend (MangaEntity, ChapterEntity) -> Unit = app.downloads::deleteDownload
) {
    private val journal by lazy { app.getSharedPreferences("migration_cleanup", Context.MODE_PRIVATE) }

    suspend fun <T> migrateAndRemove(
        original: MangaEntity,
        downloads: MigrationDownloads,
        migrate: suspend () -> Pair<T, Long>
    ): T =
        app.downloads.withIdleDownloads {
            if (journal.contains("pending:${original.id}")) {
                throw IOException("Complete the pending cleanup before starting another migration")
            }
            val (result, destinationId) = migrate()
            try {
                if (destinationId == original.id) throw IOException("Original and destination are the same entry")
                if (app.db.mangaDao().getById(original.id)?.favorite == false) {
                    removeOriginal(original, destinationId, downloads)
                    return@withIdleDownloads result
                }
                val pending = JSONArray().put(original.source).put(original.url).put(destinationId).toString()
                if (!journal.edit().putString("pending:${original.id}", pending).commit()) {
                    throw IOException("Could not save cleanup retry information")
                }
                removeOriginal(original, destinationId, downloads)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IncompleteMigrationException) {
                if (!clearPendingBeforeDeletion(original)) {
                    throw MigrationCleanupException(destinationId, e)
                }
                throw e
            } catch (e: Exception) {
                throw MigrationCleanupException(destinationId, e)
            }
            result
        }

    suspend fun retryCleanup(original: MangaEntity, destinationId: Long, downloads: MigrationDownloads) =
        app.downloads.withIdleDownloads {
            val saved = journal.getString("pending:${original.id}", null)
            if (saved != null) {
                val pending = JSONArray(saved)
                if (pending.getString(0) != original.source || pending.getString(1) != original.url ||
                    pending.getLong(2) != destinationId
                ) throw IOException("Pending cleanup identity does not match")
            } else if (app.db.mangaDao().getById(original.id)?.favorite != false) {
                throw IOException("No pending cleanup was found")
            }
            try {
                removeOriginal(original, destinationId, downloads)
            } catch (e: IncompleteMigrationException) {
                if (!clearPendingBeforeDeletion(original)) {
                    throw MigrationCleanupException(destinationId, e)
                }
                throw e
            }
        }

    private suspend fun clearPendingBeforeDeletion(original: MangaEntity): Boolean {
        val chapters = app.db.chapterDao().getAll(original.id)
        if (chapters.any { journal.contains("${original.id}:${it.id}") }) return false
        if (!journal.edit().remove("pending:${original.id}").commit()) {
            throw IOException("Could not clear cleanup retry information")
        }
        return true
    }

    suspend fun pendingDestination(original: MangaEntity, sourceId: String, target: SManga): Long? {
        val saved = journal.getString("pending:${original.id}", null) ?: return null
        val pending = JSONArray(saved)
        if (pending.getString(0) != original.source || pending.getString(1) != original.url) {
            throw IOException("Pending cleanup belongs to a different original entry")
        }
        val destination = app.db.mangaDao().getById(pending.getLong(2))
            ?: throw IOException("Pending cleanup destination is unavailable")
        val matches = if (sourceId == CombinedSource.ID && destination.source == sourceId) {
            val members = CombinedSource.decode(target.url).mapTo(HashSet(), MigrationEntryIdentity::memberKey)
            CombinedSource.decode(destination.url).any { MigrationEntryIdentity.memberKey(it) in members }
        } else {
            MigrationEntryIdentity.matches(sourceId, target, destination)
        }
        if (!matches) throw IOException("Complete the pending cleanup for the previous destination first")
        return destination.id
    }

    private suspend fun removeOriginal(original: MangaEntity, destinationId: Long, downloads: MigrationDownloads) {
        val (removed, journalKeys) = app.db.withTransaction {
            val dao = app.db.mangaDao()
            val source = dao.getById(original.id)
                ?: throw IOException("Original entry no longer exists")
            if (source.source != original.source || source.url != original.url) {
                throw IOException("Original and destination identities could not be verified")
            }
            val chapterDao = app.db.chapterDao()
            val originals = chapterDao.getAll(source.id)
            val keys = originals.map { "${source.id}:${it.id}" }
            if (source.id == destinationId) throw IOException("Original and destination are the same entry")
            val destination = dao.getById(destinationId)
                ?: throw IOException("Destination entry no longer exists")
            if (!destination.favorite || !destination.initialized) {
                throw IOException("Destination is not fully saved in the library")
            }
            val targets = chapterDao.getAll(destination.id)
            val comparison = MigrationChapterMatcher.compare(
                originals.map(MigrationChapterMatcher::from), targets.map(MigrationChapterMatcher::from)
            )
            if (originals.isEmpty() || targets.isEmpty()) {
                throw IncompleteMigrationException("Chapter list is empty; original kept for review")
            }
            if (comparison.leftOnly.isNotEmpty()) {
                val withProgress = comparison.leftOnly.count { index ->
                    originals[index].let { it.read || it.bookmark || it.lastPageRead > 0 }
                }
                throw IncompleteMigrationException(
                    "${comparison.pairs.size}/${originals.size} chapters matched; " +
                        "${comparison.leftOnly.size} missing or ambiguous ($withProgress with progress or bookmarks). " +
                        "Original kept; review the destination and retry"
                )
            }
            if (!progressTransferred(originals, targets)) {
                throw IncompleteMigrationException("Chapter progress or bookmarks could not be verified; original kept for review")
            }
            val historyTargets = comparison.pairs.associate { (old, new) -> originals[old].id to targets[new].id }
            val targetHistory = app.db.historyDao().forManga(destination.id).associateBy { it.chapterId }
            for (history in app.db.historyDao().forManga(source.id)) {
                val targetId = historyTargets[history.chapterId]
                if (targetId == null || (targetHistory[targetId]?.lastRead ?: Long.MIN_VALUE) < history.lastRead) {
                    throw IncompleteMigrationException("Some reading history could not be transferred; original kept for review")
                }
            }
            if (!source.favorite && !journal.contains("pending:${source.id}")) return@withTransaction false to keys
            if (downloads == MigrationDownloads.KEEP && keys.any(journal::contains)) {
                throw IOException("Deletion was already started; retry with Delete downloads to finish cleanup")
            }
            if (downloads == MigrationDownloads.DELETE && app.prefs.storageUri != null && app.storage.root() == null) {
                throw IOException("Download storage is unavailable; original kept for retry")
            }
            val locations = if (downloads == MigrationDownloads.KEEP) emptyMap() else originals.mapNotNull { chapter ->
                val location = app.storage.chapterDir(source, chapter, create = false)?.uri?.toString()
                if (location == null && !chapter.downloaded) null
                else (location ?: "missing:${chapter.id}") to chapter
            }.groupBy({ it.first }, { it.second })
            if (locations.isNotEmpty()) {
                val otherUris = mutableSetOf<String>()
                for (other in app.db.readingSessionDao().getAllManga()) {
                    if (other.id == source.id) continue
                    for (chapter in chapterDao.getAll(other.id)) {
                        val dir = app.storage.chapterDir(other, chapter, create = false)
                        if (dir != null) {
                            otherUris += dir.uri.toString()
                        } else if (chapter.downloaded) {
                            throw IOException("A download location could not be verified; original kept for retry")
                        }
                    }
                }
                for ((location, chapters) in locations) {
                    currentCoroutineContext().ensureActive()
                    if (location in otherUris) {
                        chapters.forEach { chapterDao.setDownloaded(it.id, false) }
                    } else {
                        val missing = location.startsWith("missing:")
                        val editor = journal.edit()
                        for (chapter in chapters) {
                            val key = "${source.id}:${chapter.id}"
                            val identity = JSONArray()
                                .put(source.source).put(source.url).put(source.title)
                                .put(chapter.url).put(chapter.name).put(chapter.scanlator)
                                .put(app.prefs.storageUri).toString()
                            if (missing && journal.getString(key, null) != identity) {
                                throw IOException("A download location could not be found; original kept for review")
                            }
                            if (!missing) editor.putString(key, identity)
                        }
                        // File deletion cannot roll back with Room; persist all intents before deleting.
                        if (!missing && !editor.commit()) throw IOException("Could not save cleanup retry information")
                        deleteDownload(source, chapters.first())
                        for (chapter in chapters.drop(1)) {
                            chapterDao.setDownloaded(chapter.id, false)
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            app.db.historyDao().deleteForManga(source.id)
            dao.setFavorite(source.id, false, 0L)
            true to keys
        }
        if (removed) app.downloads.cancelAllForManga(original.id)
        val editor = journal.edit().remove("pending:${original.id}")
        journalKeys.forEach(editor::remove)
        if (!editor.commit()) throw IOException("Could not clear cleanup retry information")
    }

    companion object {
        internal fun progressTransferred(originals: List<ChapterEntity>, targets: List<ChapterEntity>): Boolean {
            val comparison = MigrationChapterMatcher.compare(
                originals.map(MigrationChapterMatcher::from),
                targets.map(MigrationChapterMatcher::from)
            )
            if (originals.isEmpty() || targets.isEmpty()) return false
            val matches = comparison.pairs.associate { it.first to it.second }
            return originals.withIndex().all { (index, old) ->
                if (!old.read && !old.bookmark && old.lastPageRead <= 0) return@all true
                val target = matches[index]?.let(targets::get) ?: return@all false
                (!old.read || target.read) && (!old.bookmark || target.bookmark) &&
                    target.lastPageRead >= old.lastPageRead
            }
        }
    }
}
