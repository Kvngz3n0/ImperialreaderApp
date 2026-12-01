package com.imperialreader.data.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.IOException

class MadaraChapterPaginationTest {
    @Test
    fun parsesChapterReadMoreOffsetAndTotal() {
        val doc = Jsoup.parse("""<div class="chapter-readmore" data-manga-id="5314" data-offset="12" data-total="77"></div>""")

        assertEquals(MadaraChapterReadMore("5314", 12, 77), parseMadaraChapterReadMore(doc))
    }

    @Test
    fun ignoresInvalidOrMissingReadMoreMetadata() {
        assertNull(parseMadaraChapterReadMore(Jsoup.parse("<html></html>")))
        assertNull(parseMadaraChapterReadMore(Jsoup.parse("""<div class="chapter-readmore" data-manga-id="bad" data-offset="12" data-total="77"></div>""")))
    }

    @Test
    fun loadsAllOlderChapterBatches() = runBlocking {
        val offsets = mutableListOf<Int>()
        val chapters = loadMadaraOlderChapters(
            MadaraChapterReadMore("5314", 2, 5),
            "https://example.com/manga/test/",
            setOf("https://example.com/chapter-5/")
        ) { offset ->
            offsets.add(offset)
            val html = if (offset == 2) {
                """<li class="wp-manga-chapter"><a href="/chapter-3/">3</a></li><li class="wp-manga-chapter"><a href="/chapter-2/">2</a></li>"""
            } else {
                """<li class="wp-manga-chapter"><a href="/chapter-1/">1</a></li>"""
            }
            JSONObject().put("success", true).put("data", JSONObject().put("html", html)).toString()
        }
        assertEquals(listOf(2, 4), offsets)
        assertEquals(listOf("3", "2", "1"), chapters.map { it.text() })
    }

    @Test(expected = IOException::class)
    fun rejectsEmptyOlderBatch() = runBlocking {
        loadMadaraOlderChapters(MadaraChapterReadMore("1", 1, 2), "https://example.com/", emptySet()) {
            """{"success":true,"data":{"html":""}}"""
        }
        Unit
    }
}