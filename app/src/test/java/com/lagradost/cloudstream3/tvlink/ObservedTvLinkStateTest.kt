package com.lagradost.cloudstream3.tvlink

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ObservedTvLinkStateTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun discovery_counts_committed_trust_after_relaunch_and_forget() {
        val directory = folder.newFolder()
        val peer = TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 })
        TvLinkStateStore(directory).trustPeer(peer)

        val state = observeTvLinkState(TvLinkStateStore(directory))
        assertEquals(1, state.pairedPeerCount.value)
        state.trustPeer(peer.copy(name = "Den TV"))
        assertEquals(1, state.pairedPeerCount.value)
        state.trustPeer(peer.copy(deviceId = "tv-2"))
        assertEquals(2, state.pairedPeerCount.value)
        assertTrue(state.forgetPeer("tv-2"))
        assertEquals(1, state.pairedPeerCount.value)
        assertTrue(state.forgetPeer("tv-1"))
        assertEquals(0, state.pairedPeerCount.value)
    }

    @Test
    fun discovery_count_does_not_change_on_failed_trust_write_or_forget() {
        val directory = folder.newFolder()
        val state = observeTvLinkState(TvLinkStateStore(directory))
        val peer = TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 })
        state.trustPeer(peer)
        assertTrue(File(directory, TvLinkStateStore.TRUST_FILE + ".new").mkdir())

        assertThrows(IOException::class.java) {
            state.trustPeer(peer.copy(deviceId = "tv-2"))
        }
        assertEquals(1, state.pairedPeerCount.value)
        assertFalse(state.forgetPeer("tv-1"))
        assertEquals(1, state.pairedPeerCount.value)
    }
}
