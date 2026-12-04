package com.imperialreader.ui.reader

import androidx.media3.common.C
import android.media.MediaPlayer.TrackInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PawchiveVideoTracksTest {
    @Test
    fun reportsAudioWithoutVideoButNotUndeterminedTracks() {
        assertTrue(missingVideoTrack(listOf(TrackInfo.MEDIA_TRACK_TYPE_AUDIO)))
        assertFalse(missingVideoTrack(emptyList()))
        assertFalse(missingVideoTrack(listOf(TrackInfo.MEDIA_TRACK_TYPE_AUDIO, TrackInfo.MEDIA_TRACK_TYPE_UNKNOWN)))
    }

    @Test
    fun preservesPlaybackForVideosWithMultipleTracks() {
        assertFalse(missingVideoTrack(listOf(
            TrackInfo.MEDIA_TRACK_TYPE_VIDEO,
            TrackInfo.MEDIA_TRACK_TYPE_AUDIO,
            TrackInfo.MEDIA_TRACK_TYPE_VIDEO,
            TrackInfo.MEDIA_TRACK_TYPE_AUDIO,
            TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE
        )))
        assertFalse(missingVideoTrack(listOf(TrackInfo.MEDIA_TRACK_TYPE_VIDEO)))
    }

    @Test
    fun pawchivePlaybackRequiresASupportedVideoTrack() {
        assertTrue(hasPlayableVideoTrack(listOf(C.TRACK_TYPE_VIDEO to true, C.TRACK_TYPE_AUDIO to true)))
        assertFalse(hasPlayableVideoTrack(listOf(C.TRACK_TYPE_AUDIO to true)))
        assertFalse(hasPlayableVideoTrack(listOf(C.TRACK_TYPE_VIDEO to false, C.TRACK_TYPE_AUDIO to true)))
    }
}
