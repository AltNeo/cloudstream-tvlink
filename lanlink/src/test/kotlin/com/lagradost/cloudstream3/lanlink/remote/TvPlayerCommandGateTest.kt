package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPlayerCommandGateTest {
    @Test
    fun accepts_once_and_drops_duplicate_id_in_same_generation() {
        val gate = TvPlayerCommandGate(maxIdsPerGeneration = 2)
        val pause = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-1", pause))
        assertEquals(TvPlayerCommandDecision.DUPLICATE_ID, gate.decide("gen-1", pause))

        val play = PlayerCommand("cmd-2", "gen-1", PlayerAction.play)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-1", play))
        val seek = PlayerCommand("cmd-3", "gen-1", PlayerAction.seekTo, 10_000L)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-1", seek))
        // The bounded cache forgot the oldest id, but not the newest.
        assertEquals(TvPlayerCommandDecision.DUPLICATE_ID, gate.decide("gen-1", seek))
    }

    @Test
    fun drops_old_generation_and_clears_cache_for_new_generation() {
        val gate = TvPlayerCommandGate()
        val oldPause = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-1", oldPause))
        assertEquals(TvPlayerCommandDecision.STALE_GENERATION, gate.decide("gen-2", oldPause))

        val newPause = PlayerCommand("cmd-1", "gen-2", PlayerAction.pause)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-2", newPause))
        assertEquals(TvPlayerCommandDecision.STALE_GENERATION, gate.decide("gen-2", oldPause))
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-2", PlayerCommand("cmd-2", "gen-2", PlayerAction.play)))
        assertEquals(TvPlayerCommandDecision.STALE_GENERATION, gate.decide(null, newPause))
    }

    @Test
    fun observe_generation_resets_without_needing_a_command() {
        val gate = TvPlayerCommandGate()
        val cmd = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-1", cmd))
        gate.observeGeneration("gen-2")
        assertEquals(TvPlayerCommandDecision.STALE_GENERATION, gate.decide("gen-2", cmd))
        val fresh = PlayerCommand("cmd-1", "gen-2", PlayerAction.pause)
        assertEquals(TvPlayerCommandDecision.ACCEPTED, gate.decide("gen-2", fresh))
        assertTrue(gate.decide("gen-2", fresh) != TvPlayerCommandDecision.ACCEPTED)
        assertFalse(gate.decide(null, fresh) == TvPlayerCommandDecision.ACCEPTED)
    }
}
