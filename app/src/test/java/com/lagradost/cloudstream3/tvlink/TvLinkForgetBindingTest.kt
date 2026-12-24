package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGate
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGateOutcome
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    @Test
    fun tv_forget_helper_binding_delete_false_or_throw_keeps_trust_target_and_other() {
        fun fixture(onClose: MutableList<String> = mutableListOf()): Pair<TvLinkStateStore, File> {
            val dir = File(folder.root, "trust-${System.nanoTime()}")
            val store = TvLinkStateStore(dir, onSessionClose = { onClose += it })
            assertTrue(store.trustPairingPeerIfCompatible(peer("peer-a", 1)))
            assertTrue(store.trustPairingPeerIfCompatible(peer("peer-b", 2)))
            return store to dir
        }
        // Binding delete returns false: trust untouched, trust callback never invoked.
        val (trustFalse, _) = fixture()
        val order = mutableListOf<String>()
        assertFalse(
            forgetTvPeer(
                peerId = "peer-a",
                fence = { order += "fence" },
                forgetBinding = { order += "binding"; false },
                forgetTrust = { order += "trust"; trustFalse.forgetPeer(it) },
            ),
        )
        assertEquals(listOf("fence", "binding"), order)
        assertNotNull(trustFalse.peer("peer-a"))
        assertNotNull(trustFalse.peer("peer-b"))

        // Binding delete throws: helper catches and fails closed without trust deletion.
        val (trustThrow, _) = fixture()
        val throwOrder = mutableListOf<String>()
        assertFalse(
            forgetTvPeer(
                peerId = "peer-a",
                fence = { throwOrder += "fence" },
                forgetBinding = { throwOrder += "binding"; throw IllegalStateException("disk failure") },
                forgetTrust = { throwOrder += "trust"; trustThrow.forgetPeer(it) },
            ),
        )
        assertEquals(listOf("fence", "binding"), throwOrder)
        assertNotNull(trustThrow.peer("peer-a"))
        assertNotNull(trustThrow.peer("peer-b"))
    }

    @Test
    fun tv_forget_helper_trust_failure_after_approval_delete_reports_false() {
        val bindingDir = File(folder.root, "bindings-trust-fail")
        val bindingStore = ProfileBindingStore(bindingDir)
        assertTrue(record(bindingStore, "peer-a", "req-a", bindingA))
        assertTrue(record(bindingStore, "peer-b", "req-b", bindingB))
        val trustDir = File(folder.root, "trust-fail")
        val trustStore = TvLinkStateStore(trustDir)
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-a", 1)))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-b", 2)))
        var trustCalls = 0
        assertFalse(
            forgetTvPeer(
                "peer-a",
                fence = { },
                forgetBinding = bindingStore::forgetPeerDurably,
                forgetTrust = { trustCalls++; false },
            ),
        )
        assertEquals(1, trustCalls)
        assertNull(bindingStore.bindingFor("peer-a"))
        assertEquals(bindingB, bindingStore.bindingFor("peer-b")?.bindingId)
        assertNotNull(trustStore.peer("peer-a"))
        assertNotNull(trustStore.peer("peer-b"))
    }

    @Test
    fun tv_forget_helper_success_removes_exact_peer_from_both_stores_and_runs_cleanup() {
        val bindingDir = File(folder.root, "bindings-success")
        val bindingStore = ProfileBindingStore(bindingDir)
        assertTrue(record(bindingStore, "peer-a", "req-a", bindingA))
        assertTrue(record(bindingStore, "peer-b", "req-b", bindingB))
        val trustDir = File(folder.root, "trust-success")
        val closed = mutableListOf<String>()
        val trustStore = TvLinkStateStore(trustDir, onSessionClose = { closed += it })
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-a", 1)))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-b", 2)))
        val order = mutableListOf<String>()
        assertTrue(
            forgetTvPeer(
                "peer-a",
                fence = { order += "fence:$it" },
                forgetBinding = { order += "binding:$it"; bindingStore.forgetPeerDurably(it) },
                forgetTrust = { order += "trust:$it"; trustStore.forgetPeer(it) },
            ),
        )
        assertEquals(listOf("fence:peer-a", "binding:peer-a", "trust:peer-a"), order)
        assertEquals(listOf("peer-a"), closed)
        assertNull(bindingStore.bindingFor("peer-a"))
        assertEquals(bindingB, bindingStore.bindingFor("peer-b")?.bindingId)
        assertNotNull(trustStore.peer("peer-b"))
        // Durable reload keeps other peer binding/trust only.
        val reopenedBindings = ProfileBindingStore(bindingDir)
        val reopenedTrust = TvLinkStateStore(trustDir)
        assertNull(reopenedBindings.bindingFor("peer-a"))
        assertEquals(bindingB, reopenedBindings.bindingFor("peer-b")?.bindingId)
        assertNull(reopenedTrust.peer("peer-a"))
        assertNotNull(reopenedTrust.peer("peer-b"))
    }

    @Test
    fun tv_forget_helper_absent_approval_is_idempotent_success_and_removes_trust() {
        val bindingDir = File(folder.root, "bindings-absent")
        val bindingStore = ProfileBindingStore(bindingDir)
        assertTrue(bindingStore.forgetPeerDurably("peer-a"))
        assertTrue(bindingStore.forgetPeerDurably("peer-a"))
        assertTrue(record(bindingStore, "peer-b", "req-b", bindingB))
        val trustStore = TvLinkStateStore(File(folder.root, "trust-absent"))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-a", 1)))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-b", 2)))
        assertTrue(
            forgetTvPeer(
                "peer-a",
                fence = { },
                forgetBinding = bindingStore::forgetPeerDurably,
                forgetTrust = trustStore::forgetPeer,
            ),
        )
        assertNull(bindingStore.bindingFor("peer-a"))
        assertEquals(bindingB, bindingStore.bindingFor("peer-b")?.bindingId)
        assertNull(trustStore.peer("peer-a"))
        assertNotNull(trustStore.peer("peer-b"))
    }

    @Test
    fun defensive_forget_write_failure_retries_fail_while_active_then_succeed_when_writable() {
        val dir = File(folder.root, "bindings-retry-fail")
        val bindingStore = ProfileBindingStore(dir)
        assertTrue(record(bindingStore, "peer-a", "req-a", bindingA))
        val base = File(dir, ProfileBindingStore.FILE_NAME)
        val trustStore = TvLinkStateStore(File(folder.root, "trust-retry-fail"))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-a", 1)))
        assertTrue(trustStore.trustPairingPeerIfCompatible(peer("peer-b", 2)))
        // Keep durable writes failing: read-only file and directory (running as app user).
        assertTrue(base.setWritable(false))
        assertTrue(dir.setWritable(false))
        try {
            assertFalse(bindingStore.forgetPeerDurably("peer-a"))
            // Memory is fail-closed empty, but disk failure is still active.
            assertNull(bindingStore.bindingFor("peer-a"))
            assertFalse(
                forgetTvPeer(
                    "peer-a",
                    fence = { },
                    forgetBinding = bindingStore::forgetPeerDurably,
                    forgetTrust = trustStore::forgetPeer,
                ),
            )
            assertNotNull(trustStore.peer("peer-a"))
            assertNotNull(trustStore.peer("peer-b"))
            // Retry while failure is still active must also fail even with memory absent.
            assertFalse(bindingStore.forgetPeerDurably("peer-a"))
            assertFalse(
                forgetTvPeer(
                    "peer-a",
                    fence = { },
                    forgetBinding = bindingStore::forgetPeerDurably,
                    forgetTrust = trustStore::forgetPeer,
                ),
            )
            assertNotNull(trustStore.peer("peer-a"))
            assertNotNull(trustStore.peer("peer-b"))
        } finally {
            dir.setWritable(true)
            base.setWritable(true)
        }
        // Successful retry persists durable absence, then trust deletion is allowed.
        assertTrue(bindingStore.forgetPeerDurably("peer-a"))
        assertTrue(
            forgetTvPeer(
                "peer-a",
                fence = { },
                forgetBinding = bindingStore::forgetPeerDurably,
                forgetTrust = trustStore::forgetPeer,
            ),
        )
        assertNull(trustStore.peer("peer-a"))
        assertNotNull(trustStore.peer("peer-b"))
        // Reopen proves stale approval was not resurrected by the earlier failed delete.
        assertNull(ProfileBindingStore(dir).bindingFor("peer-a"))
        assertNull(TvLinkStateStore(File(folder.root, "trust-retry-fail")).peer("peer-a"))
    }

}
