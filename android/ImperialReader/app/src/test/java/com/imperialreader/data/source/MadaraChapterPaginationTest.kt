package com.imperialreader.data.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
}