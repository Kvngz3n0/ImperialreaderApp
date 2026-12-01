package com.imperialreader.data.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EHentaiImageUrlTest {
    @Test
    fun acceptsValidImageHostsUsedByTheReader() {
        assertTrue(isValidEHentaiReaderImageUrl("https://ehgt.org/ab/cd/image.jpg"))
        assertTrue(isValidEHentaiReaderImageUrl("https://e-hentai.org/full/image.webp"))
    }

    @Test
    fun rejectsNonImagesAndPlaceholders() {
        assertFalse(isValidEHentaiReaderImageUrl("https://ehgt.org/image.html"))
        assertFalse(isValidEHentaiReaderImageUrl("https://ehgt.org/thumb-placeholder.jpg"))
        assertFalse(isValidEHentaiReaderImageUrl("http://ehgt.org/image.jpg"))
    }
}