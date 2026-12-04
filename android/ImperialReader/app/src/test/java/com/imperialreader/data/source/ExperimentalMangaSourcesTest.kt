package com.imperialreader.data.source

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class ExperimentalMangaSourcesTest {
    @Test
    fun parsesToonkotsuCatalogAndChapters() {
        val catalog = JSONObject("""{"items":[{"code":"abc123","slug":"example","title":"Example","adult":false,"cover":"/cover.webp"},{"code":"bad","slug":"adult","title":"Adult","adult":true}],"hasNextPage":true}""")
        val page = ToonkotsuSource.parseCatalog(catalog, 1)
        assertEquals("https://toonkotsu.com/title/abc123-example", page.mangas.single().url)
        assertTrue(page.hasNextPage)
        val chapters = ToonkotsuSource.parseChapters(JSONArray("""[{"id":10,"n":1,"label":"Chapter 1"},{"id":11,"n":2,"label":"Chapter 2"}]"""), page.mangas.single().url)
        assertEquals(listOf("Chapter 2", "Chapter 1"), chapters.map { it.name })
        assertEquals("https://toonkotsu.com/title/abc123-example/11-chapter-2", chapters.first().url)
    }

    @Test(expected = IOException::class)
    fun rejectsIncompleteToonkotsuEncryptionMetadata() {
        ToonkotsuSource.parsePages(JSONObject("""{"pages":[{"src":"/cdn/e/image","k":"key"}]}"""))
    }

    @Test(expected = IOException::class)
    fun rejectsEncryptedPagesFromOtherHosts() {
        ToonkotsuSource.parsePages(JSONObject("""{"pages":[{"src":"https://other.example/cdn/e/image","k":"key","n":"nonce"}]}"""))
    }

    @Test(expected = IOException::class)
    fun rejectsInvalidToonkotsuKeys() {
        ToonkotsuSource.pageCipher("!!!", "AQ")
    }

    @Test
    fun parsesAndDecryptsToonkotsuPages() {
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val encodedKey = encoder.encodeToString(key)
        val encodedNonce = encoder.encodeToString(nonce)
        val pages = ToonkotsuSource.parsePages(JSONObject("""{"pages":[{"src":"/cdn/e/image","k":"$encodedKey","n":"$encodedNonce"},{"src":"/plain.webp"}]}"""))
        assertEquals("https://toonkotsu.com/cdn/e/image", pages[0].url)
        assertEquals(null, pages[1].key)
        val plain = "reader page".toByteArray()
        val encrypted = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(nonce.copyOf(16)))
            doFinal(plain)
        }
        assertArrayEquals(plain, ToonkotsuSource.pageCipher(pages[0].key!!, pages[0].nonce!!).doFinal(encrypted))
    }

    private class FakeMangaBall(
        private val json: (String) -> String = { throw IOException("JSON not expected") },
        private val form: (Map<String, String>, Map<String, String>) -> String = { _, _ -> throw IOException("form not expected") },
    ) : MangaBallSource() {
        val requests = mutableListOf<String>()
        override suspend fun getString(url: String, headers: Map<String, String>): String {
            requests += "GET $url"
            return when (url) {
                "https://mangaball.net/api/v1/title/detail/abc" ->
                    """{"data":{"id":"abc","name":"Example","author":[{"name":"An Author"}]}}"""
                "https://mangaball.net/" -> """<meta name="csrf-token" content="test-token">"""
                else -> throw IOException("Unexpected request $url")
            }
        }
        override suspend fun postChapterJson(url: String, json: String, headers: Map<String, String>): String {
            requests += "POST-JSON $url"
            assertEquals("https://mangaball.net/api/v1/chapter/chapter-listing-by-title-id", url)
            assertEquals("abc", JSONObject(json).getString("title_id"))
            assertEquals("XMLHttpRequest", headers["X-Requested-With"])
            assertEquals("https://mangaball.net/", headers["Referer"])
            return json(json)
        }
        override suspend fun postChapterForm(url: String, form: Map<String, String>, headers: Map<String, String>): String {
            requests += "POST-FORM $url"
            assertEquals("https://mangaball.net/api/v1/chapter/chapter-listing-by-title-id/", url)
            return form(form, headers)
        }
    }

    private val entry = SManga("https://mangaball.com/title-detail/abc", "Example")

    @Test
    fun mangaballPostsJsonTitleIdAndParsesFlatChapterList() = runBlocking {
        val source = FakeMangaBall(json = {
            """{"data":[
                {"id":"c1","number":1,"name":"Start","lang":"en","group":{"name":"Group"}},
                {"id":"c3","number":3,"lang":"en"},
                {"id":"c2","number":2,"lang":"en"},
                {"id":"cf","number":2,"lang":"fr"}]}"""
        })
        val chapters = source.getChapters(entry)
        assertEquals(listOf("Chapter 3", "Chapter 2", "Chapter 1 - Start"), chapters.map { it.name })
        assertEquals("https://mangaball.com/chapter-detail/c3", chapters[0].url)
        assertEquals("Group", chapters[2].scanlator)
        assertEquals(listOf("GET https://mangaball.net/api/v1/title/detail/abc", "POST-JSON https://mangaball.net/api/v1/chapter/chapter-listing-by-title-id"), source.requests)
    }

    @Test
    fun mangaballFallsBackToCsrfFormWhenJsonEndpointRejectsRequest() = runBlocking {
        for (code in listOf(400, 405, 419, 422)) {
            val source = FakeMangaBall(
                json = { throw HttpStatusException(code, "https://mangaball.net/x") },
                form = { form, headers ->
                    assertEquals(mapOf("title_id" to "abc"), form)
                    assertEquals("test-token", headers["X-CSRF-TOKEN"])
                    """{"ALL_CHAPTERS":[{"number_float":1.5,"translations":[{"id":"chapter-1","language":"en","name":"Start"}]}]}"""
                }
            )
            val chapter = source.getChapters(entry).single()
            assertEquals("https://mangaball.com/chapter-detail/chapter-1", chapter.url)
            assertEquals("Chapter 1.5 - Start", chapter.name)
        }
    }

    @Test
    fun mangaballFallsBackWhenJsonResponseLacksChapterArray() = runBlocking {
        val source = FakeMangaBall(
            json = { """{"code":422,"message":"title_id is required"}""" },
            form = { _, _ -> """{"data":[{"id":"c1","number":1,"lang":"en"}]}""" }
        )
        assertEquals(1, source.getChapters(entry).size)
    }

    @Test
    fun mangaballDoesNotHideServerOrNetworkErrorsAsEmptyLists() = runBlocking {
        val server = FakeMangaBall(json = { throw HttpStatusException(500, "u") })
        val error = runCatching { server.getChapters(entry) }.exceptionOrNull()
        assertTrue(error is HttpStatusException && error.code == 500)
        assertTrue(server.requests.none { it.startsWith("POST-FORM") })
        val offline = FakeMangaBall(json = { throw IOException("offline") })
        assertEquals("offline", runCatching { offline.getChapters(entry) }.exceptionOrNull()?.message)
    }

    @Test
    fun mangaballDistinguishesEmptyForeignAndMalformedChapterResponses() = runBlocking {
        fun failure(body: String) = runCatching {
            runBlocking { FakeMangaBall(json = { body }, form = { _, _ -> body }).getChapters(entry) }
        }.exceptionOrNull()?.message.orEmpty()
        assertTrue(failure("""{"data":[]}""").contains("lists no chapters"))
        assertTrue(failure("""{"data":[{"id":"c1","number":1,"lang":"fr"}]}""").contains("no English chapters"))
        assertTrue(failure("not json").contains("non-JSON"))
        assertTrue(failure("""{"unexpected":true}""").contains("unrecognised"))
    }

    @Test
    fun mangaballChapterListIsNotPaginatedAndKeepsDescendingOrder() {
        val rows = JSONArray((1..120).map { JSONObject("""{"id":"c$it","number":$it,"lang":"en"}""") })
        val chapters = MangaBallSource.parseChapters(rows)
        assertEquals(120, chapters.size)
        assertEquals(120f, chapters.first().chapterNumber)
        assertEquals(1f, chapters.last().chapterNumber)
        assertTrue(MangaBallSource.parseChapterResponse("""{"x":1}""") == null)
    }

    @Test
    fun parsesMangaBallCatalogAndEnglishChapters() {
        val catalog = JSONObject("""{"data":[{"id":"abc","name":"Example","image":{"file":"https://cdn.example/cover.jpg"}}],"pagination":{"page":1,"total_pages":2}}""")
        val page = MangaBallSource.parseCatalog(catalog)
        assertEquals("https://mangaball.com/title-detail/abc", page.mangas.single().url)
        assertTrue(page.hasNextPage)
        val chapters = JSONArray("""[{"id":"first","number":1,"lang":"en"},{"id":"second","number":2,"lang":"en"},{"id":"third","number":3,"lang":"fr"}]""")
        assertEquals(listOf("Chapter 2", "Chapter 1"), MangaBallSource.parseChapters(chapters).map { it.name })
    }

    @Test
    fun mangaballReadsPageImagesFromChapterHtml() {
        val pages = MangaBallSource.parsePageHtml(
            """<img src="https://gengar.poke-black-and-white.net/storage/series/001.jpg">
               <img src="https://bulbasaur.poke-black-and-white.net/covers/cover.jpg">
               <img src="https://totodile.red-and-blue.net/storage/series/002.webp">"""
        )
        assertEquals(2, pages.size)
        assertTrue(pages[0].endsWith("001.jpg"))
        assertTrue(pages[1].endsWith("002.webp"))
    }

    @Test
    fun mangaballParsesAuthorAndUsesHtmlAfterReaderEndpoint405() = runBlocking {
        val source = object : MangaBallSource() {
            override suspend fun getString(url: String, headers: Map<String, String>): String = when (url) {
                "https://mangaball.net/api/v1/title/detail/abc" ->
                    """{"data":{"id":"abc","name":"Example","author":[{"name":"An Author"}]}}"""
                "https://mangaball.net/api/v1/chapter-detail?chapter_id=chapter-1" ->
                    throw HttpStatusException(405, url)
                "https://mangaball.net/chapter-detail/chapter-1/" ->
                    """<img src="https://gengar.poke-black-and-white.net/storage/test/001.jpg">"""
                else -> throw IOException("Unexpected request $url")
            }
        }
        val details = source.getMangaDetails(SManga("https://mangaball.com/title-detail/abc", "Example"))
        assertEquals("An Author", details.author)
        val pages = source.getPages(SChapter("https://mangaball.com/chapter-detail/chapter-1", "Chapter 1"))
        assertEquals(listOf("https://gengar.poke-black-and-white.net/storage/test/001.jpg"), pages)
    }

    @Test(expected = HttpStatusException::class)
    fun mangaballPropagatesOtherReaderHttpErrors() = runBlocking {
        val source = object : MangaBallSource() {
            override suspend fun getString(url: String, headers: Map<String, String>): String =
                throw HttpStatusException(500, url)
        }
        source.getPages(SChapter("https://mangaball.net/chapter-detail/chapter-1", "Chapter 1"))
        Unit
    }
}
