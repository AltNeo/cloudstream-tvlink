package com.lagradost.cloudstream3.tvlink.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSamplingPolicyTest {
    @Test
    fun zero_sessions_or_missing_player_never_schedules_sampling() {
        assertFalse(shouldSchedulePlayerSampling(playerAttached = false, controllerAttached = false, liveTargets = false))
        assertFalse(shouldSchedulePlayerSampling(playerAttached = false, controllerAttached = false, liveTargets = true))
        assertFalse(shouldSchedulePlayerSampling(playerAttached = true, controllerAttached = false, liveTargets = true))
        assertFalse(shouldSchedulePlayerSampling(playerAttached = true, controllerAttached = true, liveTargets = false))
        assertTrue(shouldSchedulePlayerSampling(playerAttached = true, controllerAttached = true, liveTargets = true))
    }
}
