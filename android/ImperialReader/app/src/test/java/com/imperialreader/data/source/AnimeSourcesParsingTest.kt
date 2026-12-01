package com.imperialreader.data.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AnimeSourcesParsingTest {
    private val baseUrl = "https://animepahetv.to"
    private val animeId = "595e630426d2cb9f3e7314cff2707006"

    @Test
    fun parsesAnimePaheReleaseApiEpisodesAndPagination() {
        val response = """
            {
              "current_page": 1,
              "last_page": 2,
              "data": [
                {
                  "episode": 8,
                  "title": "Episode 8",
                  "session": "bced4437fcaff42c57a70f6ae2d9f14b",
                  "created_at": "2026-11-07 02:20:03"
                }
              ]
            }
        """.trimIndent()

        val page = parseAnimePaheEpisodeResponse(response, animeId, baseUrl)

        assertEquals(2, page.lastPage)
        assertEquals(1, page.episodes.size)
        assertEquals("Episode 8", page.episodes.single().name)
        assertEquals(8f, page.episodes.single().chapterNumber)
        assertEquals(
            "$baseUrl/play/$animeId/bced4437fcaff42c57a70f6ae2d9f14b",
            page.episodes.single().url
        )
        assertTrue(page.episodes.single().dateUpload > 0L)
    }

    @Test
    fun parsesAnimePaheJavaScriptServerAsWebPlayerUrl() {
        val response = """
            {
              "status": "success",
              "result": "",
              "servers": [
                {
                  "name": "Sub-Megaplay",
                  "resolution": "Multi",
                  "url": "https://megaplay.buzz/stream/s-2/849818/sub"
                }
              ]
            }
        """.trimIndent()

        val servers = parseAnimePaheServers(response, baseUrl)

        assertEquals(1, servers.size)
        assertEquals("Sub-Megaplay", servers.single().name)
        assertFalse(servers.single().dub)
        assertEquals("https://megaplay.buzz/stream/s-2/849818/sub", servers.single().url)
    }

    @Test
    fun animePaheDownloadRetainsMegaPlayCaptionTracks() = runBlocking {
        val episode = SChapter("$baseUrl/play/$animeId/release-session", "Episode 1")
        val embed = "https://megaplay.buzz/stream/s-2/849818/sub"
        val source = object : AnimePaheTvSource() {
            override suspend fun getString(url: String, headers: Map<String, String>): String = when {
                url == "$baseUrl/anime/get-servers/release-session" ->
                    """{"status":"success","servers":[{"name":"Sub-Megaplay","resolution":"Multi","url":"$embed"}]}"""
                url == embed -> {
                    assertEquals(episode.url, headers["Referer"])
                    """<div id="megaplay-player" data-id="12345"></div><script>var stream = "https://cdn.example/video.m3u8";</script>"""
                }
                url == "https://megaplay.buzz/stream/getSources?id=12345&platform=OTHER&st=other" -> {
                    assertEquals(embed, headers["Referer"])
                    """{"tracks":[{"file":"https://cdn.example/en.vtt","label":"English","kind":"captions"},{"file":"https://cdn.example/preview.vtt","kind":"thumbnails"}]}"""
                }
                else -> throw IOException("Unexpected request: $url")
            }
        }

        val pages = source.resolveDownload(episode, dub = false)!!
        assertEquals(listOf("https://cdn.example/video.m3u8"), pages.urls)
        assertEquals(listOf(SubtitleTrack("https://cdn.example/en.vtt", "English", "en")), pages.subtitles)
    }
}
