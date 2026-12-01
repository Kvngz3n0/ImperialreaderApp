package com.imperialreader.data.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaWebProtectionTest {
    @Test
    fun blocksOnlyKnownAdvertisingHostsAndSubdomains() {
        assertTrue(MediaWebProtection.blocks("https://ads.doubleclick.net/pagead"))
        assertTrue(MediaWebProtection.blocks("https://pagead2.googlesyndication.com/pagead/js/ads.js"))
        assertTrue(MediaWebProtection.blocks("https://www.googleadservices.com/redirect"))
        assertFalse(MediaWebProtection.blocks("https://doubleclick.net.example.org/video.m3u8"))
        assertFalse(MediaWebProtection.blocks("https://notdoubleclick.net/script.js"))
        assertFalse(MediaWebProtection.blocks("not a url"))
    }

    @Test
    fun allowsMediaSubtitlesAndSourceApis() {
        listOf(
            "https://anikototv.bz/ajax/server?get=123",
            "https://megaplay.buzz/stream/getSources?id=123",
            "https://animepahe.ru/api?m=release&id=123",
            "https://cdn.example.org/path/master.m3u8?token=abc",
            "https://cdn.example.org/path/0001.ts?token=abc",
            "https://cdn.example.org/path/video.mp4?token=abc",
            "https://cdn.example.org/path/subtitle.vtt?token=abc",
            "https://cdn.example.org/ads/episode.m3u8"
        ).forEach { url ->
            assertFalse(url, MediaWebProtection.blocks(url))
            assertFalse(url, MediaWebProtection.blockNavigation(url))
        }
    }

    @Test
    fun blocksAdvertisingAndExternalIntentNavigation() {
        assertTrue(MediaWebProtection.blockNavigation("https://ad.doubleclick.net/redirect"))
        assertTrue(MediaWebProtection.blockNavigation("intent://advertising#Intent;scheme=https;end"))
        assertTrue(MediaWebProtection.blockNavigation("market://details?id=example"))
        assertFalse(MediaWebProtection.blockNavigation("https://player.example.org/embed/123"))
        assertFalse(MediaWebProtection.blockNavigation("about:blank"))
    }

    @Test
    fun locksLoadedPlayerMainFrameWithoutBlockingInitialRedirectsOrFrames() {
        val loadedHost = MediaWebProtection.navigationHost("https://player.example.org/embed/123")
        val otherHost = "https://betting.example.org/landing"
        assertFalse(MediaWebProtection.blockCrossHostNavigation(otherHost, true, null))
        assertFalse(MediaWebProtection.blockCrossHostNavigation(otherHost, false, loadedHost))
        assertTrue(MediaWebProtection.blockCrossHostNavigation(otherHost, true, loadedHost))
        assertFalse(MediaWebProtection.blockCrossHostNavigation("https://player.example.org/video", true, loadedHost))
        assertFalse(MediaWebProtection.blockCrossHostNavigation("about:blank", true, loadedHost))
    }
}
