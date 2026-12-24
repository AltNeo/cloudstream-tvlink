package com.lagradost.cloudstream3.tvlink.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSourceSwitchTest {
    private class FakePlayer(var playing: Boolean, var positionMs: Long) {
        val calls = ArrayList<String>()

        fun loadSameEpisode() {
            calls += "load"
            // Upstream lifecycle: load sets isPlaying=true, then releasing the old player flips
            // isPlaying=false through its listener, so the replacement is born paused.
            playing = false
        }

        fun playOnNewPlayer() {
            calls += "play"
            playing = true
        }

        fun pauseOnNewPlayer() {
            calls += "pause"
            playing = false
        }
    }

    private fun switch(fake: FakePlayer): FakePlayer {
        PlayerSourceSwitch(
            readPlaying = { fake.playing },
            load = { fake.loadSameEpisode() },
            play = { fake.playOnNewPlayer() },
            pause = { fake.pauseOnNewPlayer() },
        ).switchSource()
        return fake
    }

    @Test
    fun paused_source_switch_pauses_new_player_without_changing_preserved_position() {
        val fake = FakePlayer(playing = false, positionMs = 29_113L)
        switch(fake)
        assertFalse("paused switch must not auto-play new source", fake.playing)
        assertEquals(29_113L, fake.positionMs)
        assertEquals(listOf("load", "pause"), fake.calls)
    }

    @Test
    fun playing_source_switch_restores_play_on_new_player_after_load_inversion() {
        val fake = FakePlayer(playing = true, positionMs = 41_500L)
        switch(fake)
        assertTrue("playing switch must stay playing after release inversion", fake.playing)
        assertEquals(41_500L, fake.positionMs)
        assertEquals(listOf("load", "play"), fake.calls)
    }

    @Test
    fun buffering_while_play_when_ready_is_restored_as_playing() {
        var playWhenReady = true
        var buffering = true
        var playing = false
        val calls = ArrayList<String>()
        val readSnapshotTruth = { playing || (buffering && playWhenReady) }
        PlayerSourceSwitch(
            readPlaying = readSnapshotTruth,
            load = {
                calls += "load"
                // release inversion leaves the replacement paused; new player starts buffering.
                playing = false
                buffering = true
                playWhenReady = false
            },
            play = {
                calls += "play"
                playWhenReady = true
                playing = true
            },
            pause = {
                calls += "pause"
                playing = false
                playWhenReady = false
            },
        ).switchSource()
        assertTrue(playing)
        assertEquals(listOf("load", "play"), calls)
    }
}
