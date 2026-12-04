package com.imperialreader.data.source

import org.junit.Assert.assertEquals
import org.junit.Test

class PawchiveMediaUrlTest {
    @Test
    fun usesApiMediaHostAndEncodesAttachmentName() {
        assertEquals(
            "https://n1.pawchive.pw/data/22e/07/video.mp4?f=Freja%20%28White%29.mp4",
            pawchiveMediaUrl("https://n1.pawchive.pw", "/22e/07/video.mp4", "Freja (White).mp4")
        )
    }

    @Test
    fun fallsBackToFileHostAndRejectsUntrustedHosts() {
        assertEquals(
            "https://file.pawchive.pw/data/video.mp4",
            pawchiveMediaUrl("https://evil.example", "video.mp4", null)
        )
        assertEquals(
            "https://file.pawchive.pw/data/video.mp4",
            pawchiveMediaUrl("http://n1.pawchive.pw", "video.mp4", "null")
        )
    }
}
