package com.imperialreader.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import com.imperialreader.data.network.CloudflareException
import java.io.IOException

class AsuraScansSourceTest {

    private class FixtureSource : AsuraScansSource() {
        val requests = mutableListOf<String>()
        var listResponse = SERIES_LIST
        var detailsResponse = SERIES_DETAILS
        var seriesLookupResponse = SERIES_LOOKUP
        var chapterResponse = CHAPTER_PAGES
        var requestFailure: IOException? = null

        override suspend fun getString(url: String, headers: Map<String, String>): String {
            requests += url
            requestFailure?.let { throw it }
            return when {
                url.contains("/api/series?") && url.contains("search=Fixture+comic") -> seriesLookupResponse
                url.contains("/api/series?") -> listResponse
                url.contains("/api/series/") && url.contains("/chapters/") -> chapterResponse
                url.contains("/api/series/") -> detailsResponse
                else -> throw IOException("Unexpected fixture request: $url")
            }
        }
    }

    @Test
    fun usesTheCurrentSeriesApiForPopularLatestSearchAndPagination() = runBlocking {
        val source = FixtureSource()
        val popular = source.getPopular(1)

        assertEquals(1, popular.mangas.size)
        assertEquals("Fixture comic", popular.mangas.single().title)
        assertEquals(
            "https://asurascans.com/comics/fixture-comic-a2cee785",
            popular.mangas.single().url
        )
        assertEquals(
            "https://cdn.asurascans.com/asura-images/covers/fixture.webp",
            popular.mangas.single().thumbnailUrl
        )
        assertTrue(popular.hasNextPage)
        assertTrue(source.requests.last().contains("/api/series?sort=popular&order=desc&limit=20&offset=0"))

        source.listResponse = SERIES_LIST_LAST_PAGE
        val latest = source.getLatest(2)
        assertFalse(latest.hasNextPage)
        assertTrue(source.requests.last().contains("/api/series?sort=latest&order=desc&limit=20&offset=20"))

        source.search("A & B", 1)
        assertTrue(source.requests.last().contains("search=A+%26+B"))
    }

    @Test
    fun parsesDetailsAndMapsCurrentApiMetadata() = runBlocking {
        val source = FixtureSource()
        val manga = SManga("https://asurascans.com/comics/fixture-comic-a2cee785", "Old title")

        val details = source.getMangaDetails(manga)

        assertEquals("Fixture comic", details.title)
        assertEquals("https://cdn.asurascans.com/asura-images/covers/fixture.webp", details.thumbnailUrl)
        assertEquals("A premise with emphasis.", details.description)
        assertEquals("Fixture Author", details.author)
        assertEquals("Fixture Artist", details.artist)
        assertEquals("Action, Fantasy", details.genre)
        assertEquals(1, details.status)
        assertEquals(
            "https://api.asurascans.com/api/series/fixture-comic-a2cee785",
            source.requests.single()
        )
    }

    @Test
    fun parsesReaderApiChapterListAndSortsNewestFirst() = runBlocking {
        val source = FixtureSource().apply { chapterResponse = CHAPTER_LIST }
        val chapters = source.getChapters(
            SManga("https://asurascans.com/comics/fixture-comic-a2cee785", "Fixture comic")
        )

        assertEquals(listOf(8f, 7f), chapters.map { it.chapterNumber })
        assertEquals("Chapter 8", chapters.first().name)
        assertEquals(
            "https://asurascans.com/comics/fixture-comic-a2cee785/chapter/8",
            chapters.first().url
        )
        assertTrue(source.requests[0].contains("/api/series?search=Fixture+comic"))
        assertEquals(2, source.requests.size)
        assertEquals(
            "https://api.asurascans.com/api/series/fixture-comic-a2cee785/chapters/8",
            source.requests[1]
        )
    }

    @Test
    fun loadsVersionedReaderImagesFromTheCurrentChapterApi() = runBlocking {
        val source = FixtureSource()
        val pages = source.getPages(
            SChapter(
                "https://asurascans.com/comics/fixture-comic-a2cee785/chapter/8",
                "Chapter 8"
            )
        )

        assertEquals(
            listOf(
                "https://cdn.asurascans.com/asura-images/chapters/fixture/8/one.webp?v=123",
                "https://cdn.asurascans.com/asura-images/chapters/fixture/8/two.webp?v=123"
            ),
            pages
        )
        assertEquals(
            "https://api.asurascans.com/api/series/fixture-comic-a2cee785/chapters/8",
            source.requests.single()
        )
    }

    @Test
    fun surfacesInvalidApiDataLockedChaptersAndInvalidSourceUrls() = runBlocking {
        val invalidList = FixtureSource().apply { listResponse = """{"meta":{"total":0}}""" }
        assertTrue(runCatching { invalidList.getPopular(1) }.exceptionOrNull() is IOException)

        val malformedJson = FixtureSource().apply { listResponse = "not json" }
        assertTrue(runCatching { malformedJson.getPopular(1) }.exceptionOrNull() is IOException)

        val lockedChapter = FixtureSource().apply {
            chapterResponse = """{"data":{"is_locked":true,"chapter":{"pages":[]}}}"""
        }
        val chapter = SChapter(
            "https://asurascans.com/comics/fixture-comic-a2cee785/chapter/8",
            "Chapter 8"
        )
        assertTrue(runCatching { lockedChapter.getPages(chapter) }.exceptionOrNull() is IOException)

        val invalidAddress = SManga("https://example.invalid/comics/fixture-comic-a2cee785", "Fixture")
        assertTrue(runCatching { FixtureSource().getMangaDetails(invalidAddress) }.exceptionOrNull() is IOException)
    }

    @Test
    fun propagatesCloudflareChallengeWhenTheChapterListApiIsBlocked() = runBlocking {
        val challenge = CloudflareException(
            "https://api.asurascans.com/api/series?search=Fixture+comic"
        )
        val source = FixtureSource().apply { requestFailure = challenge }

        val error = runCatching {
            source.getChapters(
                SManga("https://asurascans.com/comics/fixture-comic-a2cee785", "Fixture comic")
            )
        }.exceptionOrNull()

        assertSame(challenge, error)
        assertEquals(challenge.url, (error as CloudflareException).url)
    }

    private companion object {
        const val SERIES_LIST = """
            {"data":[{"id":42,"slug":"fixture-comic","title":"Fixture comic",
            "cover":"https://cdn.asurascans.com/asura-images/covers/fixture.webp",
            "public_url":"/comics/fixture-comic-a2cee785","status":"ongoing","type":"manhwa"}],
            "meta":{"total":21,"per_page":20}}
        """

        const val SERIES_LIST_LAST_PAGE = """
            {"data":[{"id":42,"slug":"fixture-comic","title":"Fixture comic",
            "cover":"https://cdn.asurascans.com/asura-images/covers/fixture.webp",
            "public_url":"/comics/fixture-comic-a2cee785"}],
            "meta":{"total":21,"per_page":20}}
        """

        const val SERIES_DETAILS = """
            {"series":{"id":42,"slug":"fixture-comic","title":"Fixture comic",
            "description":"<p>A premise <strong>with emphasis</strong>.</p>",
            "cover":"https://cdn.asurascans.com/asura-images/covers/fixture.webp",
            "status":"ongoing","type":"manhwa","author":"Fixture Author","artist":"Fixture Artist",
            "genres":[{"id":1,"name":"Action"},{"id":16,"name":"Fantasy"}]}}
        """

        const val SERIES_LOOKUP = """
            {"data":[{"id":42,"slug":"fixture-comic","title":"Fixture comic",
            "public_url":"/comics/fixture-comic-a2cee785","chapter_count":2,
            "latest_chapters":[{"number":8,"slug":"chapter-8"},{"number":7,"slug":"chapter-7"}]}],
            "meta":{"total":1,"per_page":20}}
        """

        const val CHAPTER_LIST = """
            {"data":{"is_locked":false,"chapter_list":[
            {"number":8,"slug":"chapter-8","published_at":"2026-12-13T18:13:58Z"},
            {"number":7,"slug":"chapter-7","published_at":"2026-12-12T18:13:58Z"}
            ]}}
        """

        const val CHAPTER_PAGES = """
            {"data":{"is_locked":false,"chapter":{"page_count":2,"pages":[
            {"url":"https://cdn.asurascans.com/asura-images/chapters/fixture/8/one.webp?v=123","width":900,"height":1200},
            {"url":"https://cdn.asurascans.com/asura-images/chapters/fixture/8/two.webp?v=123","width":900,"height":1200}
            ]}}}
        """
    }
}
