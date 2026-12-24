package com.lagradost.cloudstream3.tvlink.player

/**
 * Source-switch playback policy in tvlink: snapshot actual playing/paused before the same-episode
 * load, then always restore that state via Play/Pause on the newly-created player in the same
 * main action. The upstream load's old-player release listener can invert the replacement's
 * autoplay state, so both paused and playing switches restore explicitly. Position preservation
 * remains owned by loadLink(sameEpisode=true) -> saveData.
 */
internal class PlayerSourceSwitch(
    private val readPlaying: () -> Boolean,
    private val load: () -> Unit,
    private val play: () -> Unit,
    private val pause: () -> Unit,
) {
    fun switchSource() {
        val wasPlaying = readPlaying()
        load()
        if (wasPlaying) play() else pause()
    }
}
