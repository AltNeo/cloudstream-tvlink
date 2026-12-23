package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGate
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGateOutcome
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TvLinkForgetBindingTest {
    @get:Rule val folder = TemporaryFolder()
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")
    private val bindingA = "0123456789abcdef0123456789abcdef"
    private val bindingB = "fedcba9876543210fedcba9876543210"

    private fun record(store: ProfileBindingStore, peerId: String, requestId: String, bindingId: String): Boolean =
        store.recordApprovedBinding(
            authenticatedPeerId = peerId, requestId = requestId, bindingId = bindingId,
            phoneProfile = phoneProfile, tvProfile = tvProfile,
            phoneDecision = ProfileBindingDecision(requestId, approved = true, bindingId = bindingId),
            tvDecision = ProfileBindingDecision(requestId, approved = true, bindingId = bindingId),
        )

    private fun peer(id: String, keyByte: Byte) = TvLinkPeer(id, "Placeholder Phone", ByteArray(32) { keyByte })

    @Test
    fun app_peer_forgotten_path_clears_both_roles_preserves_other_peer_and_persists() {
        val phoneDir = File(folder.root, "phone/tvlink")
        val tvDir = File(folder.root, "tv/tvlink")
        val phoneStore = ProfileBindingStore(phoneDir)
        val tvStore = ProfileBindingStore(tvDir)
        TvLinkPhoneBridge.install(null, phoneStore)
        TvLinkReceiverBridge.installBindingStore(tvStore)
        try {
            assertTrue(record(phoneStore, "peer-a", "req-a", bindingA))
            assertTrue(record(tvStore, "peer-a", "req-a", bindingA))
            assertTrue(record(phoneStore, "peer-b", "req-b", bindingB))
            assertTrue(record(tvStore, "peer-b", "req-b", bindingB))
            val stateStore = TvLinkStateStore(File(folder.root, "state"), onSessionClose = ::onTvLinkPeerForgotten)
            stateStore.trustPeer(peer("peer-a", 1))
            stateStore.trustPeer(peer("peer-b", 2))
            assertTrue(stateStore.forgetPeer("peer-a"))
            assertNull(stateStore.peer("peer-a"))
            assertNotNull(stateStore.peer("peer-b"))
            assertNull(phoneStore.bindingFor("peer-a"))
            assertNull(tvStore.bindingFor("peer-a"))
            assertTrue(phoneStore.bindingFor("peer-b")?.bindingId == bindingB)
            assertTrue(tvStore.bindingFor("peer-b")?.bindingId == bindingB)
            val reopenedPhone = ProfileBindingStore(phoneDir)
            val reopenedTv = ProfileBindingStore(tvDir)
            assertNull(reopenedPhone.bindingFor("peer-a"))
            assertNull(reopenedTv.bindingFor("peer-a"))
            assertEquals(bindingB, reopenedPhone.bindingFor("peer-b")?.bindingId)
            assertEquals(bindingB, reopenedTv.bindingFor("peer-b")?.bindingId)
            assertEquals(
                ProfileGateOutcome.not_ready,
                ProfileGate.evaluate(ProfileBindingRef(2, 4, bindingA), reopenedPhone.bindingFor("peer-a"), tvProfile, "peer-a").outcome,
            )
            assertTrue(record(reopenedPhone, "peer-a", "req-new", "11111111111111111111111111111111"))
            assertEquals(
                ProfileGateOutcome.APPROVED,
                ProfileGate.evaluate(
                    ProfileBindingRef(2, 4, "11111111111111111111111111111111"),
                    reopenedPhone.bindingFor("peer-a"), tvProfile, "peer-a",
                ).outcome,
            )
        } finally {
            TvLinkPhoneBridge.install(null, null)
            TvLinkReceiverBridge.installBindingStore(null)
        }
    }
}
