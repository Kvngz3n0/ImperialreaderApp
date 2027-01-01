package com.imperialreader.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class VortexScansChapterParserTest {
    @Test
    fun prefersTheSeriesFeaturedCoverOverItsSocialPreviewImage() {
        val html = """
            <html><head><meta property="og:image" content="https://vortexscans.org/og-preview.webp"/></head>
            <body><script>
                self.__vastro__={data:${'$'}R[1]={slug:"sample-series",post:${'$'}R[2]={
                    id:5,slug:"sample-series",featuredImage:"https://cdn.example/animated-cover.gif",
                    banner:"https://cdn.example/wide-banner.png"
                },initialChapters:${'$'}R[3]=[${'$'}R[4]={id:9,slug:"chapter-1",number:1,title:""}],totalChapterCount:1};
            </script></body></html>
        """.trimIndent()

        assertEquals(
            "https://cdn.example/animated-cover.gif",
            VortexScansChapterParser.featuredImage(
                html,
                "https://vortexscans.org/series/sample-series"
            )
        )
    }

    @Test
    fun parsesAllSerializedChaptersIncludingThoseNotRenderedAsLinks() {
        val html = """
            <html><body>
                <a href="/series/sample-series/chapter-3">Chapter 3</a>
                <script>
                    self.__vastro__={initialChapters:${'$'}R[1]=[
                        ${'$'}R[2]={id:12,slug:"chapter-3",number:3,title:"Finale",updatedAt:"2025-03-01T10:00:00.000Z"},
                        ${'$'}R[3]={id:11,slug:"chapter-2",number:2,title:"Part \"Two\"",createdAt:"2025-02-01T10:00:00.000Z"},
                        ${'$'}R[4]={id:10,slug:"chapter-1",number:1,title:"",createdAt:"2025-01-01T10:00:00.000Z"}
                    ],totalChapterCount:3};
                </script>
            </body></html>
        """.trimIndent()

        val chapters = VortexScansChapterParser.parse(
            html,
            "https://vortexscans.org/series/sample-series"
        )

        assertEquals(3, chapters.size)
        assertEquals(
            listOf(
                "https://vortexscans.org/series/sample-series/chapter-3",
                "https://vortexscans.org/series/sample-series/chapter-2",
                "https://vortexscans.org/series/sample-series/chapter-1"
            ),
            chapters.map { it.url }
        )
        assertEquals("Chapter 3: Finale", chapters[0].name)
        assertEquals("Chapter 2: Part \"Two\"", chapters[1].name)
        assertEquals("Chapter 1", chapters[2].name)
    }

    @Test
    fun throwsInsteadOfReturningAChapterListKnownToBeIncomplete() {
        val html = """
            <script>self.__vastro__={initialChapters:${'$'}R[1]=[
                ${'$'}R[2]={id:12,slug:"chapter-3",number:3,title:"Finale"}
            ],totalChapterCount:2};</script>
        """.trimIndent()

        val error = runCatching {
            VortexScansChapterParser.parse(html, "https://vortexscans.org/series/sample-series")
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("VortexScans returned 1 of 2 chapters", error?.message)
    }
}
