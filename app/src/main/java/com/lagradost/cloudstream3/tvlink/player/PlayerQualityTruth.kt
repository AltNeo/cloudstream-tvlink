package com.lagradost.cloudstream3.tvlink.player

import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import com.lagradost.cloudstream3.ui.player.VideoTrack

/**
 * Reads the TV player's actual video-track override (not local UI history). Auto means no
 * explicit video override; unknown overrides are never presented as Auto or a known track.
 */
internal object PlayerQualityTruth {
    sealed interface State {
        data object Auto : State
        data class Manual(val trackId: String) : State
        data object Unknown : State
    }

    fun hasVideoOverride(parameters: TrackSelectionParameters?): Boolean =
        parameters?.overrides?.values?.any { it.type == C.TRACK_TYPE_VIDEO } == true

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun from(parameters: TrackSelectionParameters?, videos: List<VideoTrack>): State {
        if (parameters == null) return State.Unknown
        val videoOverrides = parameters.overrides.values.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (videoOverrides.isEmpty()) return State.Auto
        if (videoOverrides.size != 1) return State.Unknown
        val override = videoOverrides.single()
        val group = override.mediaTrackGroup
        val indices = override.trackIndices
        if (indices.size != 1) return State.Unknown
        val index = indices.single()
        if (index < 0 || index >= group.length) return State.Unknown
        val rawId = group.getFormat(index).id ?: return State.Unknown
        val trackId = rawId.replace(Regex("""^\d+:"""), "")
        return if (videos.any { it.id == trackId }) State.Manual(trackId) else State.Unknown
    }
}
