package com.imperialreader.data.source

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.IOException

class NineHentaiSourceTest {

    private class FixtureSource : NineHentaiSource() {
        val requests = mutableListOf<Pair<String, JSONObject>>()
        var requestFailure: IOException? = null
        var bookResponse = JSONObject(
            """{"status":true,"results":{"id":157156,"title":"Fixture gallery","total_page":2,"image_server":"https://i.9hentai.so/f4/4b/gallery/"}}"""
        )
        var searchResponse = JSONObject(
            """{"status":true,"total_count":3,"results":[
                {"id":157156,"title":"Fixture gallery","total_page":2,"image_server":"https://i.9hentai.so/f4/4b/gallery/"},
                {"id":157155,"title":"Second gallery","total_page":1,"image_server":"https://i.9hentai.so/fa/e7/second/"}]}"""
        )
        var galleryHtml = """
            <html><head><meta property="og:description" content="Fixture description"></head>
            <body><h1>Fixture gallery (English)</h1><a href="/t/23/">Sole Male</a>
            <a href="/t/16/">English</a></body></html>
        """.trimIndent()

        override suspend fun postJson(url: String, payload: JSONObject): JSONObject {
            requests += url to JSONObject(payload.toString())
            requestFailure?.let { throw it }
            return if (url.endsWith("/api/getBook")) searchResponse else bookResponse
        }

        override suspend fun getString(url: String, headers: Map<String, String>): String = galleryHtml
    }

    @Test
    fun parsesSearchResultsAndUsesTheCurrentCdnCoverPath() = runBlocking {
        val source = FixtureSource()
        val page = source.search("fixture", 1)

        assertEquals(2, page.mangas.size)
        assertEquals("Fixture gallery", page.mangas.first().title)
        assertEquals(
            "https://i.9hentai.so/f4/4b/gallery/cover-small.jpg",
            page.mangas.first().thumbnailUrl
        )
        assertTrue(page.hasNextPage)
        assertEquals("fixture", source.requests.single().second.getJSONObject("search").getString("text"))
        assertEquals(0, source.requests.single().second.getJSONObject("search").getInt("page"))
    }

    @Test
    fun parsesGalleryMetadataAndCurrentReaderImageUrls() = runBlocking {
        val source = FixtureSource()
        val entry = SManga("https://9hentai.so/g/157156/", "Original title")

        val details = source.getMangaDetails(entry)
        assertEquals("Fixture gallery (English)", details.title)
        assertEquals("Sole Male, English", details.genre)
        assertEquals("Fixture description", details.description)
        assertEquals(
            "https://i.9hentai.so/f4/4b/gallery/cover-small.jpg",
            details.thumbnailUrl
        )

        val chapter = source.getChapters(entry).single()
        assertEquals("Gallery (2 pages)", chapter.name)
        assertEquals(
            listOf(
                "https://i.9hentai.so/f4/4b/gallery/1.jpg",
                "https://i.9hentai.so/f4/4b/gallery/2.jpg"
            ),
            source.getPages(chapter)
        )
    }

    @Test
    fun supportsTheVerifiedGalleryUrlAndRejectsForeignHosts() {
        val source = FixtureSource()
        assertEquals("157156", source.galleryId("https://9hentai.so/g/157156/1/"))
        assertEquals("157156", source.galleryId("https://www.9hentai.so/g/157156/"))
        assertEquals(null, source.galleryId("http://9hentai.so/g/157156/"))
        assertEquals(null, source.galleryId("https://user@9hentai.so/g/157156/"))
        assertEquals(null, source.galleryId("https://9hentai.so:8443/g/157156/"))
        assertEquals(null, source.galleryId("https://example.com/g/157156/"))
        assertEquals(null, source.galleryId("https://9hentai.so.evil.example/g/157156/"))
        assertEquals(null, source.galleryId("https://9hentai.so/g%2F157156/"))
        assertEquals(null, source.galleryId("https://9hentai.so/g/157156%2Fevil/"))
    }

    @Test
    fun marksTheLastSearchPageWithoutIssuingAnotherPage() = runBlocking {
        val source = FixtureSource().apply {
            searchResponse = JSONObject(
                """{"status":true,"total_count":4,"results":[
                    {"id":157156,"title":"Fixture gallery","image_server":"https://i.9hentai.so/a/b/"},
                    {"id":157155,"title":"Second gallery","image_server":"https://i.9hentai.so/c/d/"}]}"""
            )
        }
        assertFalse(source.search("", 2).hasNextPage)
        assertEquals(1, source.requests.size)
    }

    @Test
    fun paginationUsesApiResultCountEvenWhenSomeEntriesAreMalformed() = runBlocking {
        val source = FixtureSource().apply {
            searchResponse = JSONObject(
                """{"status":true,"total_count":19,"results":[
                    {"id":157156,"title":"Fixture gallery","image_server":"https://i.9hentai.so/a/b/"},
                    {"id":null,"title":"Missing identifier"},
                    {"id":"https://example.invalid","title":"Invalid identifier"}]}"""
            )
        }

        val page = source.search("", 1)
        assertEquals(1, page.mangas.size)
        assertTrue(page.hasNextPage)
    }

    @Test
    fun rejectsMalformedSearchDataInsteadOfShowingAnEmptyGalleryList() = runBlocking {
        val source = FixtureSource().apply {
            searchResponse = JSONObject("""{"status":true,"results":[]}""")
        }
        val error = runCatching { source.search("missing", 1) }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test
    fun rejectsSearchFailureAndMismatchedGalleryIdentifiers() = runBlocking {
        val failedSearch = FixtureSource().apply {
            searchResponse = JSONObject("""{"status":false,"total_count":0,"results":[]}""")
        }
        assertTrue(runCatching { failedSearch.search("", 1) }.exceptionOrNull() is IOException)

        val mismatchedBook = FixtureSource().apply {
            bookResponse = JSONObject(
                """{"status":true,"results":{"id":999,"title":"Wrong gallery","total_page":1,"image_server":"https://i.9hentai.so/a/b/"}}"""
            )
        }
        val chapter = SChapter("https://9hentai.so/g/157156/", "Gallery")
        assertTrue(runCatching { mismatchedBook.getPages(chapter) }.exceptionOrNull() is IOException)

        val failedRequest = FixtureSource().apply {
            requestFailure = HttpStatusException(503, "https://9hentai.so/api/getBookByID")
        }
        assertTrue(runCatching { failedRequest.getPages(chapter) }.exceptionOrNull() is HttpStatusException)
    }

    @Test
    fun safelyOmitsAnInvalidCdnCoverUrl() = runBlocking {
        val source = FixtureSource().apply {
            searchResponse = JSONObject(
                """{"status":true,"total_count":1,"results":[
                    {"id":12,"title":"No cover","image_server":"http://example.invalid/path/"}]}"""
            )
        }
        assertEquals(null, source.search("", 1).mangas.single().thumbnailUrl)
    }

    @Test
    fun rejectsInvalidImageServersAndExcessiveGalleryPageCounts() = runBlocking {
        val source = FixtureSource()
        val chapter = SChapter("https://9hentai.so/g/157156/", "Gallery")
        val invalidServers = listOf(
            "http://i.9hentai.so/f4/4b/gallery/",
            "https://user@i.9hentai.so/f4/4b/gallery/",
            "https://i.9hentai.so.evil.example/f4/4b/gallery/",
            "https://i.9hentai.so:8443/f4/4b/gallery/"
        )

        invalidServers.forEach { server ->
            source.bookResponse = JSONObject()
                .put("status", true)
                .put(
                    "results",
                    JSONObject()
                        .put("id", 157156)
                        .put("total_page", 1)
                        .put("image_server", server)
                )
            assertTrue(runCatching { source.getPages(chapter) }.exceptionOrNull() is IOException)
        }

        source.bookResponse = JSONObject()
            .put("status", true)
            .put(
                "results",
                JSONObject()
                    .put("id", 157156)
                    .put("total_page", 10_001)
                    .put("image_server", "https://i.9hentai.so/f4/4b/gallery/")
            )
        assertTrue(runCatching { source.getPages(chapter) }.exceptionOrNull() is IOException)
    }

    @Test
    fun rejectsNegativeApiResultCounts() = runBlocking {
        val source = FixtureSource().apply {
            searchResponse = JSONObject()
                .put("status", true)
                .put("total_count", -1)
                .put("results", org.json.JSONArray())
        }
        assertTrue(runCatching { source.search("", 1) }.exceptionOrNull() is IOException)
    }
}
