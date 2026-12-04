package com.imperialreader.data.repo

import com.imperialreader.data.source.MangasPage
import com.imperialreader.data.source.SChapter
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class MigrationChapterLoaderTest {
    private class FakeSource(override val id: String) : Source {
        override val name = id
        override val lang = "en"
        override val baseUrl = "https://example.test"
        val requests = AtomicInteger()
        val chapterRequests = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        var fail = false
        override suspend fun getMangaDetails(manga: SManga): SManga {
            requests.incrementAndGet()
            val n = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, n) }
            try {
                delay(40)
                if (fail) throw IOException("network unavailable")
                return manga
            } finally {
                active.decrementAndGet()
            }
        }
        override suspend fun getChapters(manga: SManga): List<SChapter> {
            chapterRequests.incrementAndGet()
            return listOf(SChapter("${manga.url}/1", "Chapter 1"))
        }
        override suspend fun getPopular(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getLatest(page: Int) = getPopular(page)
        override suspend fun search(query: String, page: Int) = getPopular(page)
        override suspend fun getPages(chapter: SChapter) = emptyList<String>()
        override fun imageHeaders() = emptyMap<String, String>()
    }

    @Test
    fun deduplicatesRequestsLimitsSourceAndExpiresCache() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var now = 0L
            val loader = MigrationChapterLoader(scope) { now }
            val source = FakeSource("one")
            val manga = SManga("https://example.test/a?utm_source=feed", "A")
            (1..8).map { async { loader.load(source, manga) } }.awaitAll()
            assertEquals(1, source.requests.get())
            loader.load(source, SManga("http://www.example.test/a/", "A"))
            assertEquals(1, source.requests.get())
            assertEquals(1, source.chapterRequests.get())
            listOf(async { loader.load(source, SManga("b", "B")) },
                async { loader.load(source, SManga("c", "C")) }).awaitAll()
            assertEquals(1, source.peak.get())
            now = 121_000_000_000L
            loader.load(source, manga)
            assertEquals(4, source.requests.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedRequestsCanBeRetried() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val source = FakeSource("one").apply { fail = true }
            val loader = MigrationChapterLoader(scope)
            var failed = false
            try {
                loader.load(source, SManga("a", "A"))
            } catch (e: IOException) {
                failed = true
            }

            assertTrue(failed)
            source.fail = false
            assertEquals(1, loader.load(source, SManga("a", "A")).size)
            assertEquals(2, source.requests.get())
            assertEquals(1, source.chapterRequests.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun invalidatingIncompleteMatchReloadsDestination() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val source = FakeSource("one")
            val loader = MigrationChapterLoader(scope)
            val manga = SManga("a", "A")
            loader.load(source, manga)
            loader.invalidate(source, manga)
            loader.load(source, manga)
            assertEquals(2, source.chapterRequests.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingOneWaiterDoesNotCancelSharedRequest() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val source = FakeSource("one")
            val loader = MigrationChapterLoader(scope)
            val manga = SManga("a", "A")
            val first = async { loader.load(source, manga) }
            while (source.requests.get() == 0) delay(1)
            val second = async { loader.load(source, manga) }
            first.cancelAndJoin()
            assertEquals(1, second.await().size)
            assertEquals(1, source.requests.get())
        } finally {
            scope.cancel()
        }
    }
}
