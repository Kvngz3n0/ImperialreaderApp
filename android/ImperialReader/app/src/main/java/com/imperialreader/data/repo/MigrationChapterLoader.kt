package com.imperialreader.data.repo

import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.io.IOException

internal class MigrationChapterLoader(
    scope: CoroutineScope,
    private val nowNanos: () -> Long = System::nanoTime
) {
    data class Snapshot(val details: SManga, val chapters: List<SChapter>)
    private data class Key(val source: String, val url: String)
    private data class Cached(val startedAt: Long, val request: Deferred<Snapshot>)
    private val lock = Mutex()
    private val requestScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val cache = LinkedHashMap<Key, Cached>()
    private val sourceLimits = mutableMapOf<String, Semaphore>()
    private val globalLimit = Semaphore(4)

    suspend fun load(source: Source, manga: SManga): List<SChapter> =
        loadSnapshot(source, manga).chapters

    suspend fun invalidate(source: Source, manga: SManga) {
        lock.withLock {
            cache.remove(Key(source.id, MigrationEntryIdentity.canonicalUrl(manga.url)))
        }
    }

    suspend fun loadSnapshot(source: Source, manga: SManga): Snapshot {
        val key = Key(source.id, MigrationEntryIdentity.canonicalUrl(manga.url))
        val request = lock.withLock {
            val now = nowNanos()
            val existing = cache[key]
            if (existing != null && (!existing.request.isCompleted || now - existing.startedAt < TTL_NANOS)) {
                existing.request
            } else {
                val sourceLimit = sourceLimits.getOrPut(source.id) { Semaphore(1) }
                val input = manga.copy()
                val task = requestScope.async(Dispatchers.IO) {
                    sourceLimit.withPermit {
                        globalLimit.withPermit {
                            val (details, chapters) = try {
                                withTimeout(SOURCE_TIMEOUT_MS) {
                                    val details = source.getMangaDetails(input)
                                    details to source.getChapters(details)
                                }
                            } catch (e: TimeoutCancellationException) {
                                throw IOException("${source.name} timed out while loading the chapter list", e)
                            }
                            if (chapters.isEmpty() || chapters.any { it.url.isBlank() || it.name.isBlank() }) {
                                throw IOException("${source.name} returned an empty or invalid chapter list")
                            }
                            Snapshot(details.copy(), chapters.map { it.copy() })
                        }
                    }
                }
                cache[key] = Cached(now, task)
                while (cache.size > MAX_ENTRIES) {
                    val oldest = cache.entries.firstOrNull { it.value.request.isCompleted } ?: break
                    cache.remove(oldest.key)
                }
                task
            }
        }
        return try {
            request.await().let { snapshot ->
                Snapshot(snapshot.details.copy(), snapshot.chapters.map { it.copy() })
            }
        } catch (e: CancellationException) {
            if (request.isCancelled) lock.withLock {
                if (cache[key]?.request === request) cache.remove(key)
            }
            throw e
        } catch (e: Exception) {
            lock.withLock {
                if (cache[key]?.request === request) cache.remove(key)
            }
            throw e
        }
    }

    companion object {
        private const val TTL_NANOS = 120_000_000_000L
        private const val MAX_ENTRIES = 64
        private const val SOURCE_TIMEOUT_MS = 90_000L
    }
}
