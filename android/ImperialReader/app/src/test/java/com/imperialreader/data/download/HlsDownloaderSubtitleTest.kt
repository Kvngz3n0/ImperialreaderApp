package com.imperialreader.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsDownloaderSubtitleTest {
    @Test
    fun selectsSubtitleRenditionsAssociatedWithChosenVideoGroup() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="english",NAME="English",LANGUAGE="en",URI="subs/en.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="french",NAME="French",LANGUAGE="fr",URI="subs/fr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=200000,SUBTITLES="english"
            video/720.m3u8
        """.trimIndent()

        val tracks = HlsDownloader.parseSubtitleRenditions(master, "https://cdn.example/master.m3u8", "english")

        assertEquals(1, tracks.size)
        assertEquals("English", tracks.single().label)
        assertEquals("en", tracks.single().language)
        assertEquals("https://cdn.example/subs/en.m3u8", tracks.single().url)
    }

    @Test
    fun mergesSegmentedWebVttWithPlaylistOffsets() {
        val merged = HlsDownloader.mergeWebVttSegments(
            listOf(
                0L to "WEBVTT\n\n00:00:00.500 --> 00:00:01.000\nFirst\n",
                1_000L to "WEBVTT\n\n00:00:00.100 --> 00:00:00.600\nSecond\n"
            ).map { it.first to it.second }
        ).toString(Charsets.UTF_8)

        assertTrue(merged.contains("00:00:00.500 --> 00:00:01.000"))
        assertTrue(merged.contains("00:00:01.100 --> 00:00:01.600"))
        assertTrue(merged.contains("First"))
        assertTrue(merged.contains("Second"))
    }
}