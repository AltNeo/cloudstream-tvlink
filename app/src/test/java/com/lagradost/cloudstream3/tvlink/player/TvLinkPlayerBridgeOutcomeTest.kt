package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkPlayerBridgeOutcomeTest {
    private class FakeBackend(var liveLevel: Int = 8) : AudioVolumeBackend {
        var ignoreSet = false
        override fun isVolumeFixed(): Boolean = false
        override fun minLevel(): Int = 0
        override fun maxLevel(): Int = 15
        override fun currentLevel(): Int = liveLevel
        override fun setLevel(level: Int) {
            if (!ignoreSet) liveLevel = level
        }
        override fun availableOutputsFingerprint(): String = "speaker"
    }

    @Test
    fun failed_volume_execution_publishes_snapshot_with_volume_null_and_no_success_log() {
        val backend = FakeBackend(liveLevel = 8)
        val policy = TvAudioVolumePolicy(backend)
        assertEquals(PlayerVolume(0, 8, 15), policy.read())
        backend.ignoreSet = true

        val executed = policy.set(10)
        assertFalse(executed)
        val logs = ArrayList<String>()
        val resamples = ArrayList<String>()
        var publishedVolume: PlayerVolume? = PlayerVolume(0, 8, 15)
        publishVolumeCommandOutcome(
            executed = executed,
            logSuccess = { logs += "success-latency" },
            publishSuccess = { resamples += "action-resample" },
            publishFailure = { publishedVolume = policy.read() },
        )
        assertNull("failed readback must publish volume=null immediately", publishedVolume)
        assertTrue("no success latency log on failure", logs.isEmpty())
        assertTrue("failed attempt must not schedule 100ms resample", resamples.isEmpty())
    }

    @Test
    fun successful_volume_execution_logs_and_uses_after_action_publish() {
        val order = ArrayList<String>()
        publishVolumeCommandOutcome(
            executed = true,
            logSuccess = { order += "log" },
            publishSuccess = { order += "after-action" },
            publishFailure = { order += "failure" },
        )
        assertEquals(listOf("log", "after-action"), order)
    }
}
