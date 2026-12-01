package com.imperialreader.data.download

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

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

    @Test
    fun downloadsDeclaredCaptionsAlongsideHlsVideo() = runBlocking {
        val client = fakeClient(mapOf(
            "/master.m3u8" to "#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"sub\",NAME=\"English\",URI=\"captions.vtt\"\n#EXT-X-STREAM-INF:BANDWIDTH=10,SUBTITLES=\"sub\"\nvideo.m3u8",
            "/video.m3u8" to "#EXTM3U\n#EXTINF:1,\nsegment.ts\n#EXT-X-ENDLIST",
            "/segment.ts" to "video",
            "/captions.vtt" to "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nHello\n"
        ))
        val video = ByteArrayOutputStream()
        val captions = mutableListOf<HlsDownloader.DownloadedSubtitle>()
        HlsDownloader.download(client, "https://example.com/master.m3u8", emptyMap(), { video }, {}, {}, { captions.add(it) })
        assertEquals("video", video.toString("UTF-8"))
        assertEquals(1, captions.size)
        assertTrue(captions.single().bytes.toString(Charsets.UTF_8).contains("Hello"))
    }

    @Test
    fun downloadsExternalWebVttWithStreamHeaders() = runBlocking {
        val text = "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nHello\n"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://megaplay.buzz/", request.header("Referer"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(text.toResponseBody()).build()
        }.build()
        val result = HlsDownloader.downloadSubtitle(
            client, "https://cdn.example/en.vtt", mapOf("Referer" to "https://megaplay.buzz/")
        )
        assertEquals(text, result.toString(Charsets.UTF_8))
    }

    @Test(expected = IOException::class)
    fun emptyDeclaredCaptionsFailTheDownload() = runBlocking {
        val client = fakeClient(mapOf(
            "/master.m3u8" to "#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"sub\",NAME=\"English\",URI=\"captions.vtt\"\n#EXT-X-STREAM-INF:BANDWIDTH=10,SUBTITLES=\"sub\"\nvideo.m3u8",
            "/video.m3u8" to "#EXTM3U\n#EXTINF:1,\nsegment.ts\n#EXT-X-ENDLIST",
            "/segment.ts" to "video",
            "/captions.vtt" to ""
        ))
        HlsDownloader.download(client, "https://example.com/master.m3u8", emptyMap(), { ByteArrayOutputStream() }, {}, {})
    }

    private fun fakeClient(responses: Map<String, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = responses[request.url.encodedPath] ?: throw IOException("Unexpected request")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
}