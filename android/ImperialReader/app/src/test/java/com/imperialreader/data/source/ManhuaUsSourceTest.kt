package com.imperialreader.data.source

import com.imperialreader.data.network.CloudflareException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ManhuaUsSourceTest {

    private class FixtureSource : ManhuaUsSource() {
        val requests = mutableListOf<String>()
        var listingHtml = LISTING
        var detailHtml = DETAILS
        var chapterHtml = CHAPTERS
        var readerHtml = READER
        var requestFailure: IOException? = null

        override suspend fun getString(url: String, headers: Map<String, String>): String {
            requests += "GET $url"
            requestFailure?.let { throw it }
            return when {
                url.contains("post_type=wp-manga") -> listingHtml
                url.contains("m_orderby=") -> listingHtml
                url.contains("chapter") -> readerHtml
                else -> detailHtml
            }
        }

        override suspend fun postString(
            url: String,
            form: Map<String, String>,
            headers: Map<String, String>
        ): String {
            requests += "POST $url"
            requestFailure?.let { throw it }
            assertEquals("XMLHttpRequest", headers["X-Requested-With"])
            return chapterHtml
        }
    }

    @Test
    fun usesTheExistingManhuaUsIdentityAndCurrentMadaraListingPaths() = runBlocking {
        val source = FixtureSource()
        assertEquals("wp_manhuaus_com", source.id)
        assertEquals("ManhuaUS", source.name)
        assertTrue(source.nsfw)

        val popular = source.getPopular(2)
        assertEquals("GET https://manhuaus.com/manga/page/2/?m_orderby=views", source.requests.single())
        assertEquals("Example series", popular.mangas.single().title)
        assertEquals("https://www.manhuaus.com/manga/example-series/", popular.mangas.single().url)
        assertTrue(source.requests.last().contains("/manga/page/2/?m_orderby=views"))
        assertTrue(popular.hasNextPage)

        source.getLatest(3)
        assertTrue(source.requests.last().contains("/manga/page/3/?m_orderby=latest"))

        source.search("A & B", 2)
        assertTrue(source.requests.last().contains("/page/2/?s=A+%26+B&post_type=wp-manga"))
    }

    @Test
    fun parsesDetailsAndChaptersFromMadaraResponses() = runBlocking {
        val source = FixtureSource()
        val manga = SManga("https://manhuaus.com/manga/old-slug/", "Old title")

        val details = source.getMangaDetails(manga)
        assertEquals("Example series", details.title)
        assertEquals("Author One", details.author)
        assertEquals("Story description", details.description)
        assertEquals("Action, Fantasy", details.genre)
        assertEquals(1, details.status)
        assertTrue(source.requests.last().endsWith("/manga/old-slug/"))

        val chapters = source.getChapters(details)
        assertEquals(listOf("Chapter 12", "Chapter 11"), chapters.map { it.name })
        assertEquals("https://manhuaus.com/chapter-12/", chapters.first().url)
        assertTrue(source.requests.last().startsWith("POST "))
        assertTrue(source.requests.last().endsWith("/manga/old-slug/ajax/chapters/"))
    }

    @Test
    fun parsesLazyReaderImagesAndAddsTheMadaraListStyleParameter() = runBlocking {
        val source = FixtureSource()
        val pages = source.getPages(
            SChapter("https://manhuaus.com/chapter-12/", "Chapter 12")
        )

        assertEquals(listOf("https://cdn.manhuaus.com/page-1.webp"), pages)
        assertTrue(source.requests.last().endsWith("/chapter-12/?style=list"))
    }

    @Test
    fun handlesPastEndPagesHttpErrorsAndCloudflareChallengesClearly() = runBlocking {
        val pastEnd = FixtureSource().apply {
            requestFailure = HttpStatusException(404, "https://manhuaus.com/manga/page/99/")
        }
        val page = pastEnd.getPopular(99)
        assertTrue(page.mangas.isEmpty())
        assertFalse(page.hasNextPage)

        val challenge = CloudflareException("https://manhuaus.com/manga/page/1/?m_orderby=views")
        val blocked = FixtureSource().apply { requestFailure = challenge }
        assertSame(challenge, runCatching { blocked.getPopular(1) }.exceptionOrNull())

        val forbidden = FixtureSource().apply {
            requestFailure = HttpStatusException(403, "https://manhuaus.com/manga/example-series/")
        }
        val error = runCatching {
            forbidden.getMangaDetails(SManga("https://manhuaus.com/manga/example-series/", "Example"))
        }.exceptionOrNull()
        assertTrue(error is HttpStatusException && error.code == 403)

        val malformed = FixtureSource().apply { chapterHtml = "<html>unexpected response</html>" }
        val chapterError = runCatching {
            malformed.getChapters(SManga("https://manhuaus.com/manga/example-series/", "Example"))
        }.exceptionOrNull()
        assertTrue(chapterError is IOException && chapterError.message!!.contains("readable chapter list"))
    }

    private companion object {
        const val LISTING = """
            <div class="page-item-detail">
              <a href="https://www.manhuaus.com/manga/example-series/">
                <img data-src="https://cdn.manhuaus.com/cover.webp" alt="Example series">
              </a>
              <h3><a href="https://www.manhuaus.com/manga/example-series/">Example series</a></h3>
            </div>
        """

        const val DETAILS = """
            <html><body>
            <div class="post-title"><h1>Example series</h1></div>
            <div class="author-content"><a>Author One</a></div>
            <div class="description-summary"><div class="summary__content">Story description</div></div>
            <div class="summary_image"><img data-src="https://cdn.manhuaus.com/cover.webp"></div>
            <div class="genres-content"><a>Action</a><a>Fantasy</a></div>
            <div class="post-content_item"><h5>Status</h5><div class="summary-content">Ongoing</div></div>
            </body></html>
        """

        const val CHAPTERS = """
            <ul class="main">
              <li class="wp-manga-chapter">
                <a href="https://manhuaus.com/chapter-12/">Chapter 12</a>
                <span class="chapter-release-date">1 day ago</span>
              </li>
              <li class="wp-manga-chapter">
                <a href="https://manhuaus.com/chapter-11/">Chapter 11</a>
              </li>
            </ul>
        """

        const val READER = """
            <div class="reading-content">
              <img class="wp-manga-chapter-img" data-src="https://cdn.manhuaus.com/page-1.webp">
            </div>
        """
    }
}
