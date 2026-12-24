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
    fun display_name_update_is_exact_authenticated_peer_only_and_durable() {
        val directory = folder.newFolder()
        val state = observeTvLinkState(TvLinkStateStore(directory))
        val keyA = ByteArray(32) { 1 }
        val keyB = ByteArray(32) { 2 }
        state.trustPeer(TvLinkPeer("phone-1", "Old Phone", keyA, grants = setOf("play")))
        state.trustPeer(TvLinkPeer("phone-2", "Other Phone", keyB, grants = setOf("play", "control")))
        var changes = 0
        val listener = state.addPeerChangedListener { changes++ }
        try {
            assertFalse(state.updatePeerDisplayNameIfPinned("phone-1", keyB, "Spoofed"))
            assertFalse(state.updatePeerDisplayNameIfPinned("missing", keyA, "Spoofed"))
            assertFalse(state.updatePeerDisplayNameIfPinned("phone-1", keyA, "bad\nname"))
            assertFalse(state.updatePeerDisplayNameIfPinned("phone-1", keyA, "x".repeat(257)))
            assertEquals("Old Phone", state.peer("phone-1")?.name)
            assertTrue(state.updatePeerDisplayNameIfPinned("phone-1", keyA, "Pixel 9"))
            assertEquals("Pixel 9", state.peer("phone-1")?.name)
            assertEquals("Other Phone", state.peer("phone-2")?.name)
            assertEquals(setOf("play"), state.peer("phone-1")?.grants)
            assertEquals("Pixel 9", TvLinkStateStore(directory).peer("phone-1")?.name)
            assertEquals("Other Phone", TvLinkStateStore(directory).peer("phone-2")?.name)
            assertEquals(1, changes)
        } finally {
            listener.close()
        }
    }

    @Test
    fun failed_display_name_write_keeps_old_name() {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val key = ByteArray(32) { 3 }
        state.trustPeer(TvLinkPeer("phone-1", "Old Phone", key))
        assertTrue(File(directory, TvLinkStateStore.TRUST_FILE + ".new").mkdir())
        assertFalse(state.updatePeerDisplayNameIfPinned("phone-1", key, "New Phone"))
        assertEquals("Old Phone", state.peer("phone-1")?.name)
        assertEquals("Old Phone", TvLinkStateStore(directory).peer("phone-1")?.name)
    }

    @Test
    fun connected_peer_presence_is_reference_counted_and_observable() {
        val directory = folder.newFolder()
        val state = observeTvLinkState(TvLinkStateStore(directory))
        val events = ArrayList<Set<String>>()
        val listener = state.addConnectedPeersListener { events += it }
        try {
            state.onPeerConnected("phone-1")
            state.onPeerConnected("phone-1")
            state.onPeerConnected("phone-2")
            assertEquals(setOf("phone-1", "phone-2"), state.connectedPeers())
            state.onPeerDisconnected("phone-1")
            assertEquals(setOf("phone-1", "phone-2"), state.connectedPeers())
            state.onPeerDisconnected("phone-1")
            assertEquals(setOf("phone-2"), state.connectedPeers())
            assertEquals(setOf("phone-2"), events.last())
        } finally {
            listener.close()
        }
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
