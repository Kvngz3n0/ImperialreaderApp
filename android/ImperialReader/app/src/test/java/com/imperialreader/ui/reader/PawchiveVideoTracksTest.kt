package com.imperialreader.ui.reader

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
}
