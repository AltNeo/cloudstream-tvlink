package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ForegroundDiscoveryTest {
    @Test
    fun browse_foreground_paired_only() {
        val platform = FakePlatform()
        val discovery = ForegroundDiscovery(platform)
        discovery.update(false, 1)
        discovery.update(true, 0)
        assertEquals(emptyList<String>(), platform.calls)
        discovery.update(true, 1)
        discovery.update(true, 2)
        assertEquals(listOf("acquire", "start"), platform.calls)
        discovery.update(false, 2)
        assertEquals(listOf("acquire", "start", "stop", "release"), platform.calls)
        discovery.update(true, 1)
        discovery.update(true, 0)
        assertEquals(listOf("acquire", "start", "stop", "release", "acquire", "start", "stop", "release"), platform.calls)
    }

    @Test
    fun multicast_lock_released_on_stop() {
        val platform = FakePlatform()
        val discovery = ForegroundDiscovery(platform)
        discovery.update(true, 1)
        discovery.close()
        discovery.close()
        discovery.update(true, 1)
        assertEquals(listOf("acquire", "start", "stop", "release"), platform.calls)
    }

    @Test
    fun multicast_lock_released_when_browse_start_fails() {
        val platform = FakePlatform(failStart = true)
        val discovery = ForegroundDiscovery(platform)
        assertThrows(IllegalStateException::class.java) { discovery.update(true, 1) }
        assertEquals(listOf("acquire", "start", "release"), platform.calls)
    }

    @Test
    fun multicast_lock_released_when_browse_stop_fails() {
        val platform = FakePlatform(failStop = true)
        val discovery = ForegroundDiscovery(platform)
        discovery.update(true, 1)
        assertThrows(IllegalStateException::class.java) { discovery.update(false, 1) }
        assertEquals(listOf("acquire", "start", "stop", "release"), platform.calls)
    }

    private class FakePlatform(private val failStart: Boolean = false, private val failStop: Boolean = false) : DiscoveryPlatform {
        val calls = mutableListOf<String>()
        override fun acquireMulticastLock() { calls += "acquire" }
        override fun startBrowse() {
            calls += "start"
            if (failStart) throw IllegalStateException("synthetic browse failure")
        }
        override fun stopBrowse() {
            calls += "stop"
            if (failStop) throw IllegalStateException("synthetic stop failure")
        }
        override fun releaseMulticastLock() { calls += "release" }
    }
}
