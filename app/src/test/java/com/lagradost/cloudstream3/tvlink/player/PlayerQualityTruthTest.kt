package com.lagradost.cloudstream3.tvlink.player

import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import com.lagradost.cloudstream3.ui.player.VideoTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerQualityTruthTest {
    private val videoA = VideoTrack("video-1-1200", "720p", null, 1280, 720, "video/avc")
    private val videoB = VideoTrack("video-2-2500", "720p", null, 1280, 720, "video/avc")

    private fun overrideParams(id: String): TrackSelectionParameters {
        val format = Format.Builder()
            .setId("0:$id")
            .setLabel("720p")
            .setWidth(1280)
            .setHeight(720)
            .setSampleMimeType("video/avc")
            .build()
        return TrackSelectionParameters.Builder()
            .setOverrideForType(TrackSelectionOverride(TrackGroup(format), 0))
            .build()
    }

    @Test
    fun tv_remote_manual_override_then_auto_clears_local_history() {
        val manual = overrideParams("video-2-2500")
        assertTrue(PlayerQualityTruth.hasVideoOverride(manual))
        assertEquals(
            PlayerQualityTruth.State.Manual("video-2-2500"),
            PlayerQualityTruth.from(manual, listOf(videoA, videoB)),
        )

        val auto = TrackSelectionParameters.Builder().build()
        assertFalse(PlayerQualityTruth.hasVideoOverride(auto))
        assertEquals(
            PlayerQualityTruth.State.Auto,
            PlayerQualityTruth.from(auto, listOf(videoA, videoB)),
        )
    }

    @Test
    fun unknown_or_unavailable_override_is_never_reported_as_auto_or_known_track() {
        val unknownId = overrideParams("video-not-in-current-tracks")
        assertEquals(
            PlayerQualityTruth.State.Unknown,
            PlayerQualityTruth.from(unknownId, listOf(videoA, videoB)),
        )
        assertEquals(PlayerQualityTruth.State.Unknown, PlayerQualityTruth.from(null, listOf(videoA)))
    }
}
