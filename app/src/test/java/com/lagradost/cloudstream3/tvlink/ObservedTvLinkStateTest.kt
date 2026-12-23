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
    fun pairing_trust_rejects_collision_and_never_escalates_existing_grants() {
        val directory = folder.newFolder()
        val state = observeTvLinkState(TvLinkStateStore(directory))
        val keyA = ByteArray(32) { (it + 1).toByte() }
        val keyB = ByteArray(32) { (it + 2).toByte() }
        val existing = TvLinkPeer(
            "tv-1",
            "Old TV",
            keyA,
            "192.0.2.10:46910",
            setOf("play"),
        )
        state.trustPeer(existing)
        assertFalse(
            state.trustPairingPeerIfCompatible(
                existing.copy(name = "Collision", staticPublicKey = keyB),
            ),
        )
        val preserved = requireNotNull(state.peer("tv-1"))
        assertTrue(preserved.staticPublicKey.contentEquals(keyA))
        assertEquals("Old TV", preserved.name)
        assertEquals(setOf("play"), preserved.grants)
        assertEquals("192.0.2.10:46910", preserved.endpoint)
        assertTrue(
            state.trustPairingPeerIfCompatible(
                existing.copy(name = "Renamed TV", grants = TvLinkPeer.DEFAULT_GRANTS),
            ),
        )
        val sameKey = requireNotNull(state.peer("tv-1"))
        assertTrue(sameKey.staticPublicKey.contentEquals(keyA))
        assertEquals("Renamed TV", sameKey.name)
        assertEquals(setOf("play"), sameKey.grants)
        assertFalse(state.updatePeerEndpointIfPinned("missing", keyA, "192.0.2.11:46910"))
        assertTrue(state.updatePeerEndpointIfPinned("tv-1", keyA, "192.0.2.11:46910"))
        assertEquals("192.0.2.11:46910", requireNotNull(state.peer("tv-1")).endpoint)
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
