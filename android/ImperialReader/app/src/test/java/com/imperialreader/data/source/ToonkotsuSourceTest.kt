package com.imperialreader.data.source

import com.imperialreader.data.network.CloudflareException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI

class ToonkotsuSourceTest {

    private class FixtureSource : ToonkotsuSource() {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        var browseResponse = BROWSE
        var latestResponse = LATEST
        var titlesResponse = TITLES
        var chaptersResponse = CHAPTERS
        var seriesResponse = SERIES
        var readerResponse = READER
        var requestFailure: IOException? = null
        var pageProbeResponses = listOf(200)
        val pageProbes = mutableListOf<String>()

        override suspend fun getString(url: String, headers: Map<String, String>): String {
            requests += url to headers
            requestFailure?.let { throw it }
            return when {
                url.contains("/cdn/v1/latest?") -> latestResponse
                url.contains("/api/browse?") -> browseResponse
                url.contains("/api/titles?ids=") -> titlesResponse
                url.contains("/api/chapters/") -> chaptersResponse
                url.contains("/cdn/v1/series/") -> seriesResponse
                url.contains("/api/manga/chapter/") -> readerResponse
                else -> throw IOException("Unexpected Toonkotsu request: $url")
            }
        }

        override suspend fun probePage(url: String): Int {
            pageProbes += url
            return pageProbeResponses.getOrElse(pageProbes.lastIndex) { pageProbeResponses.last() }
        }
    }

    @Test
    fun usesCurrentBrowseAndLatestEndpointsWithCorrectPagination() = runBlocking {
        val source = FixtureSource()
        val popular = source.getPopular(2)

        assertEquals("https://toonkotsu.com/manga/manga-123", popular.mangas.single().url)
        assertEquals(
            "https://img.toonkotsu.com/api/cover/manga-123/cover.webp?s=512",
            popular.mangas.single().thumbnailUrl
        )
        assertTrue(popular.hasNextPage)
        assertEquals(
            "https://toonkotsu.com/api/browse?rating=safe%2Csuggestive&sort=follows&page=1",
            source.requests[0].first
        )
        assertEquals("application/json", source.requests[0].second["Accept"])
        assertEquals(null, source.requests[0].second["Origin"])

        val latest = source.getLatest(3)
        assertEquals("Latest series", latest.mangas.single().title)
        assertTrue(source.requests[1].first.contains("/cdn/v1/latest?limit=42&page=3&sfw=1"))
        assertFalse(latest.hasNextPage)

        source.search("A & B", 1)
        assertEquals(
            "https://toonkotsu.com/api/browse?rating=safe%2Csuggestive&sort=relevance&q=A+%26+B",
            source.requests[2].first
        )
    }

    @Test
    fun usesTheBrowseApiPageCountToStopAtTheFinalPage() {
        val lastPage = ToonkotsuSource.parseCatalog(
            org.json.JSONObject("""{"page":2,"pages":3,"items":[]}"""),
            page = 3
        )

        assertFalse(lastPage.hasNextPage)
    }

    @Test
    fun loadsCurrentTitleDetailsAndChaptersFromTheirDedicatedEndpoints() = runBlocking {
        val source = FixtureSource()
        val manga = SManga("https://toonkotsu.com/manga/manga-123", "Old title")

        val details = source.getMangaDetails(manga)
        assertEquals("Example series", details.title)
        assertEquals("Author One, Author Two", details.author)
        assertEquals("Artist One", details.artist)
        assertEquals("Action, Fantasy", details.genre)
        assertEquals(1, details.status)
        assertEquals("https://toonkotsu.com/api/titles?ids=manga-123", source.requests.last().first)
        assertEquals("application/json", source.requests.last().second["Accept"])

        val chapters = source.getChapters(details)
        assertEquals("https://toonkotsu.com/api/chapters/manga-123", source.requests.last().first)
        assertEquals(listOf(12f, 11f), chapters.map { it.chapterNumber })
        assertEquals("https://toonkotsu.com/read/chapter-12~scan-a?manga=manga-123", chapters.first().url)
        assertEquals("Chapter 12 - The Return", chapters.first().name)
        assertEquals("Scan A & Scan B", chapters.first().scanlator)
        assertTrue(chapters.first().dateUpload > 0L)
        assertEquals("https://toonkotsu.com/read/chapter-11~scan-a?manga=manga-123", chapters[1].url)
        assertEquals("https://toonkotsu.com/", source.imageHeaders()["Referer"])
    }

    @Test
    fun rejectsAnEmptyCurrentChapterListWithoutTreatingItAsAValidRefresh() = runBlocking {
        val source = FixtureSource().apply { chaptersResponse = """{"chapters":[]}""" }

        val error = runCatching {
            source.getChapters(SManga("https://toonkotsu.com/manga/manga-123", "Example series"))
        }.exceptionOrNull()

        assertTrue(error is IOException && error.message!!.contains("returned no chapters"))
    }

    @Test
    fun loadsReaderImagesFromCurrentAndLegacyChapterUrls() = runBlocking {
        val source = FixtureSource()

        val currentPages = source.getPages(
            SChapter("https://toonkotsu.com/read/chapter-12~scan-a?manga=manga-123", "Chapter 12")
        )
        assertEquals(22, currentPages.size)
        assertEquals(
            "https://img.toonkotsu.com/api/page/chapter-12~scan-a/data/0",
            currentPages.first()
        )
        assertEquals(
            listOf("https://img.toonkotsu.com/api/page/chapter-12~scan-a/data/0"),
            source.pageProbes
        )
        assertEquals("https://toonkotsu.com/api/chapters/manga-123", source.requests.last().first)
        assertEquals("application/json", source.requests.last().second["Accept"])
        assertTrue(
            currentPages.all { url ->
                val uri = URI(url)
                uri.isAbsolute && uri.scheme == "https" && uri.host == "img.toonkotsu.com" &&
                    uri.path.startsWith("/api/page/") && uri.rawQuery == null
            }
        )

        assertEquals(
            listOf("https://toonkotsu.com/cdn/plain-page.webp"),
            source.getPages(SChapter("https://toonkotsu.com/chapter/120", "Chapter 12"))
        )
        assertTrue(source.requests.last().first.endsWith("/api/manga/chapter/120"))

        source.getPages(
            SChapter("https://toonkotsu.com/title/a1234-example-series/120-chapter-12", "Chapter 12")
        )
        assertTrue(source.requests.last().first.endsWith("/api/manga/chapter/120"))
    }

    @Test
    fun usesTheDirectImageRouteOnlyAfterTheCanonicalPageProbeFails() = runBlocking {
        val source = FixtureSource().apply { pageProbeResponses = listOf(403, 200) }

        val pages = source.getPages(
            SChapter("https://toonkotsu.com/read/chapter-12~scan-a?manga=manga-123", "Chapter 12")
        )

        assertEquals(
            listOf(
                "https://img.toonkotsu.com/api/page/chapter-12~scan-a/data/0",
                "https://img.toonkotsu.com/api/page/chapter-12~scan-a/data/0?r=1"
            ),
            source.pageProbes
        )
        assertEquals(22, pages.size)
        assertTrue(pages.all { it.endsWith("?r=1") })
    }

    @Test
    fun reportsWhenBothCanonicalAndDirectImageRoutesFail() = runBlocking {
        val source = FixtureSource().apply { pageProbeResponses = listOf(404, 403) }

        val error = runCatching {
            source.getPages(
                SChapter("https://toonkotsu.com/read/chapter-12~scan-a?manga=manga-123", "Chapter 12")
            )
        }.exceptionOrNull()

        assertTrue(error is HttpStatusException && error.code == 403)
        assertEquals(
            "https://img.toonkotsu.com/api/page/chapter-12~scan-a/data/0?r=1",
            (error as HttpStatusException).message?.substringAfter("for ")
        )
    }

    @Test
    fun rejectsCurrentChapterResponsesWithoutUsablePages() = runBlocking {
        val source = FixtureSource().apply {
            chaptersResponse = CHAPTERS.replace("\"pages\":22", "\"pages\":0")
        }

        val error = runCatching {
            source.getPages(
                SChapter("https://toonkotsu.com/read/chapter-12~scan-a?manga=manga-123", "Chapter 12")
            )
        }.exceptionOrNull()

        assertTrue(error is IOException && error.message!!.contains("page count"))
    }

    @Test
    fun reportsReaderResponsesThatRequireAVerifiedSession() = runBlocking {
        val source = FixtureSource().apply { readerResponse = """{"wrap":"verified-session-required"}""" }

        val error = runCatching {
            source.getPages(SChapter("https://toonkotsu.com/chapter/120", "Chapter 12"))
        }.exceptionOrNull()

        assertTrue(error is IOException && error.message!!.contains("verified reader session"))
    }

    @Test
    fun propagatesHttpAndCloudflareFailuresAndRejectsMalformedJson() = runBlocking {
        val notFound = FixtureSource().apply {
            requestFailure = HttpStatusException(404, "https://toonkotsu.com/api/browse")
        }
        val httpError = runCatching { notFound.getPopular(1) }.exceptionOrNull()
        assertTrue(httpError is HttpStatusException && httpError.code == 404)

        val challenge = CloudflareException("https://toonkotsu.com/cdn/v1/browse")
        val blocked = FixtureSource().apply { requestFailure = challenge }
        assertSame(challenge, runCatching { blocked.getPopular(1) }.exceptionOrNull())

        val malformed = FixtureSource().apply { browseResponse = "not json" }
        assertTrue(runCatching { malformed.getPopular(1) }.exceptionOrNull() is IOException)
    }

    private companion object {
        const val BROWSE = """
            {"page":1,"pages":3,"items":[{"id":"manga-123","title":"Example series",
            "cover":"cover.webp","adult":false}]}
        """

        const val LATEST = """
            {"items":[{"chapter":{"id":120,"n":12,"label":"Chapter 12"},
            "series":{"hid":"b5678","slug":"latest-series","title":"Latest series",
            "cover":"/covers/latest.webp","adult":false}}]}
        """

        const val TITLES = """
            {"items":[{"id":"manga-123","title":"Example series","cover":"cover.webp",
            "authors":["Author One","Author Two"],"artists":["Artist One"],
            "tagNames":["Action","Fantasy"],"status":"Ongoing"}]}
        """

        const val CHAPTERS = """
            {"chapters":[
                {"id":"chapter-11~scan-a","number":"11","title":"The Beginning",
                 "pages":18,"date":"2026-02-01T10:00:00.000Z","groups":["Scan A"]},
                {"id":"chapter-12~scan-a","number":"12","title":"The Return",
                 "pages":22,"date":"2026-02-02T10:00:00.000Z","groups":["Scan A","Scan B"]}
            ]}
        """

        const val SERIES = """
            {"series":{"hid":"a1234","slug":"example-series","title":"Example series",
            "description":"A description","authors":["Author One","Author Two"],
            "tags":["Action","Fantasy"],"status":"Ongoing","cover":"/covers/example.webp"},
            "chapters":[
                {"id":120,"n":12,"label":"Chapter 12","at":1700000000000,
                 "group":{"name":"Scan group"},
                 "alts":[{"id":119,"label":"Chapter 12 alt","at":1700000000000,"group":{"name":"Alt group"}}]},
                {"id":118,"n":11,"label":"Chapter 11"}
            ]}
        """

        const val READER = """
            {"chapter":{"pages":[{"src":"/cdn/plain-page.webp"}]}}
        """
    }

}
