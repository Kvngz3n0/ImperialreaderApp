package com.imperialreader.data.book

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WattpadSourceTest {
    @Test
    fun parsesStorySearchResults() {
        val stories = JSONArray(
            """[{"id":"123","title":"A Story","url":"https://www.wattpad.com/story/123-a-story","cover":"https://img.wattpad.com/cover.jpg","user":{"name":"Author"},"description":"Summary"}]"""
        )

        val item = WattpadSource.parseStories(stories).single()
        assertEquals("123", item.id)
        assertEquals("A Story", item.title)
        assertEquals("Author", item.author)
        assertEquals("https://img.wattpad.com/cover.jpg", item.coverUrl)
        assertEquals("Summary", item.description)
    }

    @Test
    fun parsesPublishedPartsInReadingOrder() {
        val parts = JSONArray(
            """[{"id":1,"title":"Ch0","url":"https://www.wattpad.com/1-story-ch0"},{"id":2,"title":"Ch1","url":"https://www.wattpad.com/2-story-ch1"},{"id":3,"title":"Draft","url":"https://www.wattpad.com/3-draft","draft":true}]"""
        )

        val chapters = WattpadSource.parseParts(parts)
        assertEquals(listOf("Ch0", "Ch1"), chapters.map { it.title })
        assertEquals(listOf("https://www.wattpad.com/1-story-ch0", "https://www.wattpad.com/2-story-ch1"), chapters.map { it.url })
    }

    @Test
    fun extractsReadableChapterBodyOnly() {
        val html = """<article class="story-part"><div class="text"><p>First paragraph</p><p>Second paragraph</p><script>bad()</script></div></article>"""

        val content = WattpadSource.parseChapterContent(html)
        assertTrue(content.contains("First paragraph"))
        assertTrue(content.contains("Second paragraph"))
        assertTrue(!content.contains("bad()"))
    }
}