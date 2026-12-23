package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileGateTest {
    private val bindingId1 = "0123456789abcdef0123456789abcdef"
    private val bindingId2 = "fedcba9876543210fedcba9876543210"

    private fun storedBinding(
        peerId: String = "peer-opaque-a",
        phoneIndex: Int = 2,
        tvIndex: Int = 4,
        phoneName: String = "Phone Profile",
        tvName: String = "Living Room Profile",
        bindingId: String = bindingId1,
    ) = ProfileBinding(
        peerId = peerId,
        phoneAccountKeyIndex = phoneIndex,
        tvAccountKeyIndex = tvIndex,
        phoneProfileName = phoneName,
        tvProfileName = tvName,
        bindingId = bindingId,
    )

    private fun ref(
        peerId: String = "peer-opaque-a",
        phoneIndex: Int = 2,
        tvIndex: Int = 4,
        bindingId: String = bindingId1,
    ) = ProfileBindingRef(
        peerId = peerId,
        phoneAccountKeyIndex = phoneIndex,
        tvAccountKeyIndex = tvIndex,
        bindingId = bindingId,
    )

    private fun activeProfile(
        index: Int = 4,
        name: String = "Living Room Profile",
        locked: Boolean = false,
    ) = ProfileSnapshot(accountKeyIndex = index, profileName = name, locked = locked)

    @Test
    fun profile_gate_accepts_explicitly_approved_binding_fixture() {
        val directory = File(Files.createTempDirectory("tvlink-gate-test").toFile(), "tvlink")
        val store = ProfileBindingStore(directory)
        val approved = store.recordApprovedBinding(
            authenticatedPeerId = "peer-opaque-a",
            requestId = "request-1",
            bindingId = bindingId1,
            phoneProfile = ProfileSnapshot(2, "Phone Profile", locked = false),
            tvProfile = ProfileSnapshot(4, "Living Room Profile", locked = false),
            phoneDecision = ProfileBindingDecision("request-1", approved = true, bindingId = bindingId1),
            tvDecision = ProfileBindingDecision("request-1", approved = true, bindingId = bindingId1),
        )
        assertTrue(approved)
        val binding = store.bindingFor("peer-opaque-a")!!

        val result = ProfileGate.evaluate(
            ref = ref(),
            storedBinding = binding,
            activeProfile = activeProfile(),
            authenticatedPeerId = "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.APPROVED, result.outcome)
        assertTrue(result.approved)
        assertNull(result.reasonDetail)
        assertNull(result.wireReason)
        assertFalse(result.toString().contains("Living Room Profile"))
        assertFalse(result.toString().contains("peer-opaque-a"))
        assertFalse(result.toString().contains(bindingId1))
    }

    @Test
    fun profile_gate_rejects_mismatch_locked_and_wrong_binding_id() {
        val binding = storedBinding()

        val locked = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(locked = true),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_locked, locked.outcome)
        assertFalse(locked.approved)
        assertNull(locked.reasonDetail)
        assertEquals(HandoffReason.profile_locked, locked.wireReason)

        val lockedWithMismatch = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(index = 99, name = "Other Profile", locked = true),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_locked, lockedWithMismatch.outcome)
        assertNull(lockedWithMismatch.reasonDetail)

        val missingActive = ProfileGate.evaluate(ref(), binding, null, "peer-opaque-a")
        assertEquals(ProfileGateOutcome.profile_locked, missingActive.outcome)
        assertNull(missingActive.reasonDetail)

        val changedName = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(name = "Changed TV Profile"),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, changedName.outcome)
        assertEquals("Living Room Profile", changedName.reasonDetail)
        assertEquals("Living Room Profile", changedName.detail)
        assertEquals(HandoffReason.profile_mismatch, changedName.wireReason)

        val changedIndex = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(index = 5),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, changedIndex.outcome)
        assertEquals("Living Room Profile", changedIndex.reasonDetail)

        val changedPhoneIndex = ProfileGate.evaluate(
            ref(phoneIndex = 9),
            binding,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, changedPhoneIndex.outcome)

        val changedTvRefIndex = ProfileGate.evaluate(
            ref(tvIndex = 9),
            binding,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, changedTvRefIndex.outcome)

        val wrongBindingId = ProfileGate.evaluate(
            ref(bindingId = bindingId2),
            binding,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, wrongBindingId.outcome)
        assertEquals("Living Room Profile", wrongBindingId.reasonDetail)

        val invalidBindingIdRef = ProfileGate.evaluate(
            ref(bindingId = "NOT-A-32-HEX-ID"),
            binding,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, invalidBindingIdRef.outcome)

        val invalidStoredId = ProfileGate.evaluate(
            ref(bindingId = "NOT-A-32-HEX-ID"),
            storedBinding(bindingId = "NOT-A-32-HEX-ID"),
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, invalidStoredId.outcome)
        assertNull(invalidStoredId.reasonDetail)

        val noStoredBinding = ProfileGate.evaluate(
            ref(),
            null,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, noStoredBinding.outcome)
        assertNull(noStoredBinding.reasonDetail)

        val blankRefPeer = ProfileGate.evaluate(
            ref(peerId = ""),
            binding,
            activeProfile(),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, blankRefPeer.outcome)
        assertNull(blankRefPeer.reasonDetail)

        val blankTrustedPeer = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(),
            "",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, blankTrustedPeer.outcome)
        assertNull(blankTrustedPeer.reasonDetail)

        val tooLongPeer = "p".repeat(257)
        val tooLongTrustedPeer = ProfileGate.evaluate(
            ref(peerId = tooLongPeer),
            storedBinding(peerId = tooLongPeer),
            activeProfile(),
            tooLongPeer,
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, tooLongTrustedPeer.outcome)
        assertNull(tooLongTrustedPeer.reasonDetail)

        // Existing trusted peer ids may contain spaces/Unicode; compare authenticated session id.
        val existingPeerId = "Living Room TV \u4f60"
        val compatiblePeer = ProfileGate.evaluate(
            ref(peerId = existingPeerId),
            storedBinding(peerId = existingPeerId),
            activeProfile(),
            existingPeerId,
        )
        assertEquals(ProfileGateOutcome.APPROVED, compatiblePeer.outcome)
        assertNull(compatiblePeer.reasonDetail)

        val invalidActiveName = ProfileGate.evaluate(
            ref(),
            binding,
            activeProfile(name = "Bad\nProfile"),
            "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, invalidActiveName.outcome)
        assertEquals("Living Room Profile", invalidActiveName.reasonDetail)

        assertFalse(changedName.toString().contains("Living Room Profile"))
        assertFalse(changedName.toString().contains(bindingId1))
    }

    @Test
    fun profile_gate_rejects_peer_confusion_without_detail_fixture() {
        val bindingForA = storedBinding(peerId = "peer-opaque-a", tvName = "Private Profile A")

        val wireRefOtherPeer = ProfileGate.evaluate(
            ref = ref(peerId = "peer-opaque-b"),
            storedBinding = bindingForA,
            activeProfile = activeProfile(name = "Private Profile A"),
            authenticatedPeerId = "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, wireRefOtherPeer.outcome)
        assertNull(wireRefOtherPeer.reasonDetail)

        val trustedContextOtherPeer = ProfileGate.evaluate(
            ref = ref(peerId = "peer-opaque-a"),
            storedBinding = bindingForA,
            activeProfile = activeProfile(name = "Private Profile A"),
            authenticatedPeerId = "peer-opaque-b",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, trustedContextOtherPeer.outcome)
        assertNull(trustedContextOtherPeer.reasonDetail)

        val storedFromOtherPeer = ProfileGate.evaluate(
            ref = ref(peerId = "peer-opaque-a"),
            storedBinding = storedBinding(peerId = "peer-opaque-b", tvName = "Private Profile B"),
            activeProfile = activeProfile(name = "Private Profile B"),
            authenticatedPeerId = "peer-opaque-a",
        )
        assertEquals(ProfileGateOutcome.profile_mismatch, storedFromOtherPeer.outcome)
        assertNull(storedFromOtherPeer.reasonDetail)
        assertFalse(storedFromOtherPeer.toString().contains("Private Profile B"))
    }

    @Test
    fun profile_gate_omits_unsafe_or_long_mismatch_detail_and_status_is_valid() {
        val unsafeDetails = listOf(
            "p".repeat(65),
            "\u4f60".repeat(22), // 66 UTF-8 bytes
            "https://media.example/profile",
            "Profile\u202Ename",
            "Profile\u2028name",
        )
        unsafeDetails.forEachIndexed { index, storedName ->
            val binding = storedBinding(tvName = storedName)
            val result = ProfileGate.evaluate(
                ref = ref(),
                storedBinding = binding,
                activeProfile = activeProfile(index = 5, name = "Different Profile"),
                authenticatedPeerId = "peer-opaque-a",
            )
            assertEquals("fixture $index mismatch", ProfileGateOutcome.profile_mismatch, result.outcome)
            assertNull("fixture $index must omit unsafe detail", result.reasonDetail)
            val status = HandoffStatus(
                id = "handoff-$index",
                state = HandoffState.REJECTED,
                reason = result.wireReason,
                reasonDetail = result.reasonDetail,
            )
            assertEquals(HandoffReason.profile_mismatch, status.reason)
            val encoded = WireCodec.encode(WireCodec.handoffStatusEnvelope(status, sequence = 1))
            assertTrue(encoded.contains("profile_mismatch"))
        }

        listOf("x".repeat(64), "Kids: A", "The www Show").forEach { safeName ->
            val safeResult = ProfileGate.evaluate(
                ref = ref(),
                storedBinding = storedBinding(tvName = safeName),
                activeProfile = activeProfile(index = 5, name = "Different Profile"),
                authenticatedPeerId = "peer-opaque-a",
            )
            assertEquals(ProfileGateOutcome.profile_mismatch, safeResult.outcome)
            assertEquals(safeName, safeResult.reasonDetail)
            assertNotNull(safeResult.reasonDetail)
        }
    }
}
