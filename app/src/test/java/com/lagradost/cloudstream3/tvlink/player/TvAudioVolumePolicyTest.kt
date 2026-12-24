package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvAudioVolumePolicyTest {
    private class FakeBackend(
        var fixed: Boolean = false,
        var min: Int = 0,
        var max: Int = 15,
        var liveLevel: Int = 8,
        var outputs: String = "speaker",
    ) : AudioVolumeBackend {
        val setCalls = ArrayList<Int>()
        var throwOnSet = false
        var ignoreSet = false
        var throwOnRead = false

        override fun isVolumeFixed(): Boolean = fixed
        override fun minLevel(): Int = min
        override fun maxLevel(): Int = max
        override fun currentLevel(): Int {
            if (throwOnRead) throw IllegalStateException("read failed")
            return liveLevel
        }

        override fun setLevel(level: Int) {
            setCalls += level
            if (throwOnSet) throw SecurityException("set failed")
            if (!ignoreSet) liveLevel = level
        }

        override fun availableOutputsFingerprint(): String = outputs
    }

    @Test
    fun verified_capability_reads_live_level_and_tv_remote_changes_while_paused() {
        val backend = FakeBackend(min = 2, max = 15, liveLevel = 8)
        val policy = TvAudioVolumePolicy(backend)
        assertEquals(PlayerVolume(2, 8, 15), policy.read())
        assertEquals(listOf(8), backend.setCalls) // same-level call/readback probe only

        assertEquals(PlayerVolume(2, 8, 15), policy.read())
        assertEquals("no probe on every read once verified", listOf(8), backend.setCalls)

        // External TV-remote change is reflected by the next snapshot read.
        backend.liveLevel = 5
        assertEquals(PlayerVolume(2, 5, 15), policy.read())
        assertEquals(listOf(8), backend.setCalls)

        assertTrue(policy.set(10))
        assertEquals(10, backend.liveLevel)
        assertEquals(listOf(8, 10), backend.setCalls)
        assertEquals(PlayerVolume(2, 10, 15), policy.read())
    }

    @Test
    fun fixed_volume_and_invalid_ranges_are_unavailable_without_set_changes() {
        val fixed = FakeBackend(fixed = true)
        val fixedPolicy = TvAudioVolumePolicy(fixed)
        assertNull(fixedPolicy.read())
        assertFalse(fixedPolicy.set(10))
        assertTrue(fixed.setCalls.isEmpty())

        for (bad in listOf(
            FakeBackend(min = -1, liveLevel = 0, max = 15),
            FakeBackend(min = 5, liveLevel = 5, max = 5),
            FakeBackend(min = 0, liveLevel = 0, max = 256),
            FakeBackend(min = 2, liveLevel = 1, max = 15),
            FakeBackend(min = 2, liveLevel = 16, max = 15),
        )) {
            assertNull(TvAudioVolumePolicy(bad).read())
        }

        // Policy change without device add/remove is re-read (fixed can become writable).
        fixed.fixed = false
        fixed.liveLevel = 4
        assertEquals(PlayerVolume(0, 4, 15), fixedPolicy.read())
    }

    @Test
    fun route_invalidation_reprobes_current_level_not_a_nonzero_test_value() {
        val backend = FakeBackend(min = 2, max = 15, liveLevel = 8)
        val policy = TvAudioVolumePolicy(backend)
        assertEquals(PlayerVolume(2, 8, 15), policy.read())
        backend.outputs = "hdmi"
        backend.fixed = true
        assertNull(policy.read())
        backend.fixed = false
        backend.liveLevel = 3
        assertEquals(PlayerVolume(2, 3, 15), policy.read())
        assertEquals(listOf(8, 3), backend.setCalls) // same-level probes only; no test tone/level

        policy.invalidate()
        assertEquals(PlayerVolume(2, 3, 15), policy.read())
        assertEquals(listOf(8, 3, 3), backend.setCalls)
    }

    @Test
    fun actual_change_readback_mismatch_or_exception_hides_until_route_invalidates() {
        val backend = FakeBackend(liveLevel = 8)
        val policy = TvAudioVolumePolicy(backend)
        assertEquals(PlayerVolume(0, 8, 15), policy.read())
        backend.ignoreSet = true
        assertFalse(policy.set(10))
        assertNull("readback mismatch must hide stale verified speaker state", policy.read())
        assertFalse(policy.set(9))

        // Route change/invalidation allows a fresh re-evaluation.
        backend.outputs = "other"
        backend.ignoreSet = false
        assertEquals(PlayerVolume(0, 8, 15), policy.read())

        backend.ignoreSet = true
        assertFalse(policy.set(12))
        assertNull(policy.read())
        backend.ignoreSet = false
        policy.invalidate()
        assertEquals(PlayerVolume(0, 8, 15), policy.read())

        backend.throwOnSet = true
        assertFalse(policy.set(11))
        assertNull(policy.read())
        backend.throwOnSet = false
        policy.invalidate()
        assertEquals(PlayerVolume(0, 8, 15), policy.read())
    }

    @Test
    fun same_level_probe_cannot_hide_a_set_readback_failure() {
        val backend = FakeBackend(min = 0, max = 15, liveLevel = 5)
        val policy = TvAudioVolumePolicy(backend)
        assertEquals(PlayerVolume(0, 5, 15), policy.read())
        backend.ignoreSet = true
        // Prior verification cannot be reused for an actual level change.
        assertFalse(policy.set(9))
        assertNull(policy.read())
    }
}
