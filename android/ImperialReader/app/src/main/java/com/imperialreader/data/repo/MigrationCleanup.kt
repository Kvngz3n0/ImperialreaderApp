package com.imperialreader.data.repo

import android.content.Context
import androidx.room.withTransaction
import com.imperialreader.App
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.CombinedSource
import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import java.io.IOException
import java.net.URI

internal enum class MigrationDownloads { DELETE, KEEP }
internal data class DuplicateMigrationPair(val original: MangaEntity, val duplicate: MangaEntity)
internal data class PendingMigrationSummary(val original: String, val destination: String)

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

    suspend fun pendingMigrationSummaries(): List<PendingMigrationSummary> {
        val records = journal.all.filterKeys { it.startsWith("pending:") }
        return records.mapNotNull { (key, raw) ->
            val originalId = key.removePrefix("pending:").toLongOrNull() ?: return@mapNotNull null
            val record = runCatching { JSONArray(raw as String) }.getOrNull() ?: return@mapNotNull null
            val original = app.db.mangaDao().getById(originalId)
            val destinationId = record.optLong(2, -1L)
            val destination = if (destinationId > 0L) app.db.mangaDao().getById(destinationId) else null
            PendingMigrationSummary(
                original = original?.title ?: "Entry $originalId",
                destination = destination?.title ?: "destination needs review"
            )
        }
    }

    suspend fun duplicatePairs(): List<DuplicateMigrationPair> {
        val favorites = app.db.mangaDao().getFavorites()
        val pairs = linkedMapOf<Pair<Long, Long>, DuplicateMigrationPair>()
        favorites.groupBy { "${it.source}\u0000${MigrationEntryIdentity.canonicalUrl(it.url)}" }
            .values.forEach { addPairs(it, pairs) }
        favorites.mapNotNull { manga ->
            val host = runCatching { URI(manga.url).host?.lowercase() }.getOrNull() ?: return@mapNotNull null
            "${manga.source}\u0000$host\u0000${MigrationMatcher.normalize(manga.title)}" to manga
        }.groupBy({ it.first }, { it.second }).values.forEach { addPairs(it, pairs) }
        return pairs.values.toList()
    }

    suspend fun mergeDuplicate(
        original: MangaEntity,
        duplicate: MangaEntity,
        downloads: MigrationDownloads
    ): MangaMigrationResult {
        val candidate = SManga(
            url = duplicate.url,
            title = duplicate.title,
            thumbnailUrl = duplicate.coverUrl,
            author = duplicate.author,
            artist = duplicate.artist,
            description = duplicate.description,
            genre = duplicate.genre,
            status = duplicate.status
        )
        if (!MigrationEntryIdentity.matches(duplicate.source, candidate, original)) {
            throw IOException("The entries no longer match; duplicate merge was cancelled")
        }
        val destinationChapters = app.db.chapterDao().getAll(duplicate.id).map { chapter ->
            SChapter(
                url = chapter.url,
                name = chapter.name,
                dateUpload = chapter.dateUpload,
                chapterNumber = chapter.chapterNumber,
                scanlator = chapter.scanlator
            )
        }
        return migrateAndRemove(original, downloads) {
            val result = MangaMigrationManager(app.repo).migrate(
                from = original,
                target = candidate,
                targetSourceId = duplicate.source,
                preparedTarget = MigrationChapterLoader.Snapshot(candidate, destinationChapters)
            )
            result to result.manga.id
        }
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
            if (!progressTransferred(originals, targets)) {
                throw IncompleteMigrationException(
                    "Destination chapters are unavailable or progress could not be verified; original kept for review"
                )
            }
            val sourceHistory = app.db.historyDao().forManga(source.id)
            val historyChapterIds = sourceHistory.mapTo(HashSet()) { it.chapterId }
            val requiredIndexes = originals.indices.filter { index ->
                val chapter = originals[index]
                chapter.read || chapter.bookmark || chapter.lastPageRead > 0 ||
                    chapter.id in historyChapterIds
            }
            val historyMapping = MigrationChapterMatcher.mapProgress(
                originals.map(MigrationChapterMatcher::from),
                targets.map(MigrationChapterMatcher::from),
                requiredIndexes
            ).mapKeys { (sourceIndex, _) -> originals[sourceIndex].id }
                .mapValues { (_, targetIndex) -> targets[targetIndex].id }
            val targetHistory = app.db.historyDao().forManga(destination.id).associateBy { it.chapterId }
            for (history in sourceHistory) {
                val targetId = historyMapping[history.chapterId]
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
        internal fun recordPendingBeforeFavorite(app: App, original: MangaEntity, destinationId: Long): Boolean {
            val value = JSONArray()
                .put(original.source)
                .put(original.url)
                .put(destinationId)
                .toString()
            return app.getSharedPreferences("migration_cleanup", Context.MODE_PRIVATE)
                .edit()
                .putString("pending:${original.id}", value)
                .commit()
        }

        internal fun clearPendingAfterRolledBackFavorite(app: App, originalId: Long) {
            app.getSharedPreferences("migration_cleanup", Context.MODE_PRIVATE)
                .edit()
                .remove("pending:$originalId")
                .commit()
        }

        private fun addPairs(
            entries: List<MangaEntity>,
            output: MutableMap<Pair<Long, Long>, DuplicateMigrationPair>
        ) {
            for (i in entries.indices) {
                for (j in i + 1 until entries.size) {
                    val left = entries[i]
                    val right = entries[j]
                    val candidate = SManga(
                        url = right.url,
                        title = right.title,
                        author = right.author,
                        artist = right.artist
                    )
                    if (MigrationEntryIdentity.matches(right.source, candidate, left)) {
                        val key = minOf(left.id, right.id) to maxOf(left.id, right.id)
                        output.putIfAbsent(key, DuplicateMigrationPair(left, right))
                    }
                }
            }
        }

        internal fun progressTransferred(originals: List<ChapterEntity>, targets: List<ChapterEntity>): Boolean {
            if (targets.isEmpty() && originals.any { it.read || it.bookmark || it.lastPageRead > 0 }) return false
            val required = originals.indices.filter { index ->
                val chapter = originals[index]
                chapter.read || chapter.bookmark || chapter.lastPageRead > 0
            }
            val matches = MigrationChapterMatcher.mapProgress(
                originals.map(MigrationChapterMatcher::from),
                targets.map(MigrationChapterMatcher::from),
                required
            )
            return originals.withIndex().all { (index, old) ->
                if (!old.read && !old.bookmark && old.lastPageRead <= 0) return@all true
                val target = matches[index]?.let(targets::get) ?: return@all false
                (!old.read || target.read) && (!old.bookmark || target.bookmark) &&
                    target.lastPageRead >= old.lastPageRead
            }
        }
    }
}
