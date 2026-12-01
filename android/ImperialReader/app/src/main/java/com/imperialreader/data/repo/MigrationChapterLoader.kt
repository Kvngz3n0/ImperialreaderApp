package com.imperialreader.data.repo

import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

internal class MigrationChapterLoader(
    scope: CoroutineScope,
    private val nowNanos: () -> Long = System::nanoTime
) {
    private data class Key(val source: String, val url: String)
    private data class Cached(val startedAt: Long, val request: Deferred<List<SChapter>>)
    private val lock = Mutex()
    private val requestScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val cache = LinkedHashMap<Key, Cached>()
    private val sourceLimits = mutableMapOf<String, Semaphore>()
    private val globalLimit = Semaphore(4)

    suspend fun load(source: Source, manga: SManga): List<SChapter> {
        val key = Key(source.id, manga.url)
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
                            val details = source.getMangaDetails(input)
                            val chapters = source.getChapters(details)
                            if (chapters.isEmpty() || chapters.any { it.url.isBlank() || it.name.isBlank() }) {
                                throw IOException("${source.name} returned an empty or invalid chapter list")
                            }
                            chapters.map { it.copy() }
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
            request.await()
        } catch (e: Exception) {
            if (request.isCancelled) lock.withLock {
                if (cache[key]?.request === request) cache.remove(key)
            }
            throw e
        }
    }

    companion object {
        private const val TTL_NANOS = 120_000_000_000L
        private const val MAX_ENTRIES = 64
    }
}
