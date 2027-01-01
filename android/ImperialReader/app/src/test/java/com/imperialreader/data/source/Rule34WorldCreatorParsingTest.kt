package com.imperialreader.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Rule34WorldCreatorParsingTest {
    @Test
    fun recognizesTypedCreatorSuffixWithoutPromotingOrdinaryTags() {
        val html = """
            <html><body>
            <h4>
                <a href="/blue_hair">Blue hair</a>
                <a href="/sample_character">Sample character</a>
                <a href="/sparrow_%28artist%29">Sparrow (artist)</a>
            </h4>
            </body></html>
        """.trimIndent()

        val post = Rule34WorldSource.parsePost(html, "https://rule34.world/post/1433364")

        assertEquals(
            listOf(Rule34WorldSource.Creator("Sparrow", "https://rule34.world/sparrow_%28artist%29")),
            post.creators
        )
    }

    @Test
    fun typedCreatorSuffixDoesNotBypassBlockedPostTags() {
        val html = """
            <html><head><meta name="keywords" content="underage, sample_tag"></head><body>
            <a href="/sparrow_%28artist%29">Sparrow (artist)</a>
            </body></html>
        """.trimIndent()

        val post = Rule34WorldSource.parsePost(html, "https://rule34.world/post/1433364")

        assertTrue(Rule34WorldSource.isBlockedTags(post.tags))
    }
}
