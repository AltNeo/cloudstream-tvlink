package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBindingStoreTest {
    private val bindingId1 = "0123456789abcdef0123456789abcdef"
    private val bindingId2 = "fedcba9876543210fedcba9876543210"
    private val bindingId3 = "11111111111111111111111111111111"

    private fun directory(): File {
        val root = Files.createTempDirectory("tvlink-binding-test").toFile()
        return File(root, "tvlink")
    }

    private fun profile(
        index: Int = 2,
        name: String = "Phone Profile",
        locked: Boolean = false,
    ) = ProfileSnapshot(accountKeyIndex = index, profileName = name, locked = locked)

    private fun decision(
        requestId: String = "request-1",
        approved: Boolean = true,
        bindingId: String? = bindingId1,
    ) = ProfileBindingDecision(requestId = requestId, approved = approved, bindingId = bindingId)

    private fun record(
        store: ProfileBindingStore,
        peerId: String = "peer-opaque-a",
        requestId: String = "request-1",
        bindingId: String = bindingId1,
        phoneProfile: ProfileSnapshot = profile(2, "Phone Profile"),
        tvProfile: ProfileSnapshot = profile(4, "Living Room Profile"),
        phoneDecision: ProfileBindingDecision = decision(requestId, true, bindingId),
        tvDecision: ProfileBindingDecision = decision(requestId, true, bindingId),
        stillCurrent: () -> Boolean = { true },
    ): Boolean = store.recordApprovedBinding(
        authenticatedPeerId = peerId,
        requestId = requestId,
        bindingId = bindingId,
        phoneProfile = phoneProfile,
        tvProfile = tvProfile,
        phoneDecision = phoneDecision,
        tvDecision = tvDecision,
        stillCurrent = stillCurrent,
    )

    @Test
    fun still_current_false_refuses_exact_peer_and_preserves_other_binding() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, peerId = "peer-other", requestId = "request-other", bindingId = bindingId1))
        assertFalse(
            record(
                store,
                peerId = "peer-forgotten",
                requestId = "request-forgotten",
                bindingId = bindingId2,
                stillCurrent = { false },
            ),
        )
        assertNull(store.bindingFor("peer-forgotten"))
        assertEquals(bindingId1, store.bindingFor("peer-other")?.bindingId)
        val reopened = ProfileBindingStore(dir)
        assertNull(reopened.bindingFor("peer-forgotten"))
        assertEquals(bindingId1, reopened.bindingFor("peer-other")?.bindingId)
    }

    @Test
    fun profile_binding_round_trip_and_bounds() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertFalse(File(dir, ProfileBindingStore.FILE_NAME).exists())

        assertTrue(record(store))
        val stored = store.bindingFor("peer-opaque-a")
        assertNotNull(stored)
        assertEquals("peer-opaque-a", stored!!.peerId)
        assertEquals(2, stored.phoneAccountKeyIndex)
        assertEquals(4, stored.tvAccountKeyIndex)
        assertEquals("Phone Profile", stored.phoneProfileName)
        assertEquals("Living Room Profile", stored.tvProfileName)
        assertEquals(bindingId1, stored.bindingId)

        val reopened = ProfileBindingStore(dir)
        assertEquals(stored, reopened.bindingFor("peer-opaque-a"))

        // UTF-8 byte bounds for profile names (not character count).
        val maxMultibyte = "\u4f60".repeat(85) + "a" // 256 bytes
        assertEquals(256, maxMultibyte.toByteArray(Charsets.UTF_8).size)
        assertTrue(record(
            store,
            peerId = "peer-bounds-ok",
            requestId = "request-bounds-ok",
            bindingId = bindingId2,
            phoneProfile = profile(3, maxMultibyte),
            tvProfile = profile(5, "n".repeat(256)),
        ))
        assertFalse(record(
            store,
            peerId = "peer-bounds-over",
            requestId = "request-bounds-over",
            bindingId = bindingId3,
            phoneProfile = profile(3, maxMultibyte + "a"),
            tvProfile = profile(5, "TV Profile"),
        ))
        assertFalse(record(
            store,
            peerId = "peer-bounds-over-unicode",
            requestId = "request-bounds-over-unicode",
            bindingId = "22222222222222222222222222222222",
            phoneProfile = profile(3, "\u4f60".repeat(86)),
            tvProfile = profile(5, "TV Profile"),
        ))

        // Request ids are opaque ASCII <=128; peer ids bounded text <=256 for identity compat.
        assertTrue(record(
            store,
            peerId = "peer with space \u4f60",
            requestId = "r".repeat(128),
            bindingId = "33333333333333333333333333333333",
            phoneProfile = profile(2, "Kids: A"),
            tvProfile = profile(4, "The www Show"),
        ))
        assertFalse(record(store, peerId = "p".repeat(257), requestId = "request-peer-too-long",
            bindingId = "44444444444444444444444444444444"))
        assertFalse(record(store, peerId = "peer-request-long", requestId = "r".repeat(129),
            bindingId = "44444444444444444444444444444444"))
        assertFalse(record(store, peerId = "", requestId = "request-blank-peer",
            bindingId = "44444444444444444444444444444444"))
        assertFalse(record(store, peerId = "peer\nid", requestId = "request-peer-newline",
            bindingId = "44444444444444444444444444444444"))
        assertFalse(record(store, peerId = "peer\u202Eid", requestId = "request-peer-bidi",
            bindingId = "44444444444444444444444444444444"))

        // Binding id is exactly 32 lowercase hex chars.
        for (invalidId in listOf(
            "",
            "0".repeat(31),
            "0".repeat(33),
            "A".repeat(32),
            "g".repeat(32),
            "0123456789abcdef0123456789abcdeF",
        )) {
            assertFalse("invalid binding id must be rejected", record(
                store,
                peerId = "peer-bad-id-${invalidId.length}-${invalidId.hashCode()}",
                requestId = "request-bad-id",
                bindingId = invalidId,
                phoneDecision = decision("request-bad-id", true, invalidId),
                tvDecision = decision("request-bad-id", true, invalidId),
            ))
        }

        // Controls, bidi/format, and line/paragraph separators are rejected.
        val unsafeNames = listOf(
            "Phone\nProfile",
            "Phone\u0000Profile",
            "Phone\u202EProfile",
            "Phone\u200EProfile",
            "Phone\u2028Profile",
            "Phone\u2029Profile",
            "\uD800",
        )
        unsafeNames.forEachIndexed { index, badName ->
            assertFalse("unsafe profile name $index must be rejected", record(
                store,
                peerId = "peer-unsafe-$index",
                requestId = "request-unsafe-$index",
                bindingId = "55555555555555555555555555555555",
                phoneProfile = profile(2, badName),
            ))
        }
    }

    @Test
    fun profile_binding_corrupt_or_oversize_fails_closed() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store))
        val file = File(dir, ProfileBindingStore.FILE_NAME)
        assertTrue(file.exists())

        val wrongDigest = file.readBytes()
        wrongDigest[wrongDigest.lastIndex] = (wrongDigest.last().toInt() xor 1).toByte()
        file.writeBytes(wrongDigest)
        val wrongDigestStore = ProfileBindingStore(dir)
        assertNull(wrongDigestStore.bindingFor("peer-opaque-a"))
        // Next explicit both-approved record writes a fresh atomic file.
        assertTrue(record(wrongDigestStore, requestId = "request-fresh", bindingId = bindingId2))
        assertEquals(bindingId2, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)

        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val garbageStore = ProfileBindingStore(dir)
        assertNull(garbageStore.bindingFor("peer-opaque-a"))
        assertTrue(record(garbageStore, requestId = "request-fresh-garbage", bindingId = bindingId3))
        assertEquals(bindingId3, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)

        file.writeBytes(ByteArray(0))
        val emptyStore = ProfileBindingStore(dir)
        assertNull(emptyStore.bindingFor("peer-opaque-a"))
        assertTrue(record(emptyStore, requestId = "request-fresh-empty", bindingId = bindingId1))
        assertEquals(bindingId1, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)

        val oversizeDir = directory()
        assertTrue(record(ProfileBindingStore(oversizeDir)))
        RandomAccessFile(File(oversizeDir, ProfileBindingStore.FILE_NAME), "rw").use { raf ->
            raf.setLength(ProfileBindingStore.MAX_FILE_BYTES.toLong() + 1L)
        }
        val oversizeStore = ProfileBindingStore(oversizeDir)
        assertNull(oversizeStore.bindingFor("peer-opaque-a"))
        assertTrue(record(oversizeStore, requestId = "request-fresh-oversize", bindingId = bindingId2))
        assertEquals(bindingId2, ProfileBindingStore(oversizeDir).bindingFor("peer-opaque-a")!!.bindingId)
    }

    @Test
    fun profile_binding_only_records_both_approved_decisions() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        val file = File(dir, ProfileBindingStore.FILE_NAME)

        val rejectedFixtures = listOf(
            "phone-declined" to record(
                store,
                requestId = "phone-declined",
                phoneDecision = decision("phone-declined", approved = false, bindingId = null),
                tvDecision = decision("phone-declined", approved = true, bindingId = bindingId1),
            ),
            "tv-declined" to record(
                store,
                requestId = "tv-declined",
                phoneDecision = decision("tv-declined", approved = true, bindingId = bindingId1),
                tvDecision = decision("tv-declined", approved = false, bindingId = null),
            ),
            "both-declined" to record(
                store,
                requestId = "both-declined",
                phoneDecision = decision("both-declined", approved = false, bindingId = null),
                tvDecision = decision("both-declined", approved = false, bindingId = null),
            ),
            "phone-request-mismatch" to record(
                store,
                requestId = "expected-request",
                phoneDecision = decision("other-request", approved = true, bindingId = bindingId1),
                tvDecision = decision("expected-request", approved = true, bindingId = bindingId1),
            ),
            "tv-request-mismatch" to record(
                store,
                requestId = "expected-request",
                phoneDecision = decision("expected-request", approved = true, bindingId = bindingId1),
                tvDecision = decision("other-request", approved = true, bindingId = bindingId1),
            ),
            "phone-id-mismatch" to record(
                store,
                requestId = "id-mismatch-1",
                phoneDecision = decision("id-mismatch-1", approved = true, bindingId = bindingId2),
                tvDecision = decision("id-mismatch-1", approved = true, bindingId = bindingId1),
            ),
            "tv-id-mismatch" to record(
                store,
                requestId = "id-mismatch-2",
                phoneDecision = decision("id-mismatch-2", approved = true, bindingId = bindingId1),
                tvDecision = decision("id-mismatch-2", approved = true, bindingId = bindingId2),
            ),
            "missing-phone-id" to record(
                store,
                phoneDecision = decision("request-1", approved = true, bindingId = null),
            ),
            "missing-tv-id" to record(
                store,
                tvDecision = decision("request-1", approved = true, bindingId = null),
            ),
            "locked-phone" to record(
                store,
                requestId = "locked-phone",
                phoneProfile = profile(2, "Phone Profile", locked = true),
            ),
            "locked-tv" to record(
                store,
                requestId = "locked-tv",
                tvProfile = profile(4, "Living Room Profile", locked = true),
            ),
        )
        rejectedFixtures.forEach { (label, accepted) ->
            assertFalse("$label must not be accepted", accepted)
        }
        assertFalse("declines/cancellations must store nothing", file.exists())
        assertNull(store.bindingFor("peer-opaque-a"))

        // A decline/cancel after an existing binding mutates nothing.
        assertTrue(record(store, requestId = "approved", bindingId = bindingId1))
        assertFalse(record(
            store,
            requestId = "cancel",
            bindingId = bindingId2,
            phoneDecision = decision("cancel", approved = false, bindingId = null),
            tvDecision = decision("cancel", approved = true, bindingId = bindingId2),
        ))
        assertEquals(bindingId1, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)

        // Cancellation fixtures never create a new peer binding.
        assertFalse(record(
            store,
            peerId = "peer-cancel-only",
            requestId = "cancel-only",
            bindingId = bindingId2,
            phoneDecision = decision("cancel-only", approved = false, bindingId = null),
            tvDecision = decision("cancel-only", approved = false, bindingId = null),
        ))
        assertNull(store.bindingFor("peer-cancel-only"))
    }

    @Test
    fun profile_binding_name_snapshot_no_image_field() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(
            store,
            phoneProfile = profile(2, "Phone Profile"),
            tvProfile = profile(4, "Living Room Profile"),
        ))
        val stored = store.bindingFor("peer-opaque-a")!!
        assertEquals("Phone Profile", stored.phoneProfileName)
        assertEquals("Living Room Profile", stored.tvProfileName)

        fun instanceFields(type: Class<*>): Set<String> =
            type.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { it.name }
                .toSet()

        val snapshotFields = instanceFields(ProfileSnapshot::class.java)
        val bindingFields = instanceFields(ProfileBinding::class.java)
        assertEquals(setOf("accountKeyIndex", "profileName", "locked"), snapshotFields)
        assertEquals(
            setOf(
                "peerId",
                "phoneAccountKeyIndex",
                "tvAccountKeyIndex",
                "phoneProfileName",
                "tvProfileName",
                "bindingId",
            ),
            bindingFields,
        )
        val forbidden = listOf("image", "poster", "avatar", "pin", "cookie", "token")
        (snapshotFields + bindingFields).forEach { field ->
            assertFalse("unexpected field $field", forbidden.any { field.lowercase().contains(it) })
        }

        val snapshotText = profile(2, "Phone Profile", locked = false).toString()
        assertFalse(snapshotText.contains("Phone Profile"))
        val bindingText = stored.toString()
        assertFalse(bindingText.contains("Living Room Profile"))
        assertFalse(bindingText.contains("Phone Profile"))
        assertFalse(bindingText.contains("peer-opaque-a"))
        assertFalse(bindingText.contains(bindingId1))

        val files = dir.list().orEmpty().toSet()
        assertEquals(setOf(ProfileBindingStore.FILE_NAME), files)
        assertEquals(ProfileBindingStore.FILE_NAME, "handoff-bindings.bin")
    }

    @Test
    fun profile_binding_replaces_id_and_revokes_old_id() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, requestId = "request-1", bindingId = bindingId1))
        assertTrue(record(store, requestId = "request-2", bindingId = bindingId2))
        assertEquals(bindingId2, store.bindingFor("peer-opaque-a")!!.bindingId)
        assertEquals(bindingId2, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)

        assertTrue(store.revokeBinding("peer-opaque-a"))
        assertNull(store.bindingFor("peer-opaque-a"))
        assertFalse(store.revokeBinding("peer-opaque-a"))
        val reopened = ProfileBindingStore(dir)
        assertNull(reopened.bindingFor("peer-opaque-a"))
        assertTrue(record(reopened, requestId = "request-3", bindingId = bindingId3))
        assertEquals(bindingId3, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingId)
        assertTrue(reopened.forgetPeer("peer-opaque-a"))
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))
    }

    @Test
    fun profile_binding_revoked_id_rejected_after_reload_fresh_id_accepted() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, requestId = "request-1", bindingId = bindingId1))
        assertTrue(store.revokeBinding("peer-opaque-a"))

        val reopened = ProfileBindingStore(dir)
        assertNull(reopened.bindingFor("peer-opaque-a"))
        val oldRef = com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef(
                phoneAccountKeyIndex = 2,
            tvAccountKeyIndex = 4,
            bindingId = bindingId1,
        )
        assertEquals(
            ProfileGateOutcome.not_ready,
            ProfileGate.evaluate(oldRef, null, profile(4, "Living Room Profile"), "peer-opaque-a").outcome,
        )
        // Fresh TV-issued random id at next explicit both-approved consent.
        assertTrue(record(reopened, requestId = "request-2", bindingId = bindingId2))
        val stored = reopened.bindingFor("peer-opaque-a")!!
        assertEquals(
            ProfileGateOutcome.profile_mismatch,
            ProfileGate.evaluate(oldRef, stored, profile(4, "Living Room Profile"), "peer-opaque-a").outcome,
        )
        val newRef = oldRef.copy(bindingId = bindingId2)
        assertEquals(
            ProfileGateOutcome.APPROVED,
            ProfileGate.evaluate(newRef, stored, profile(4, "Living Room Profile"), "peer-opaque-a").outcome,
        )
    }

    @Test
    fun profile_binding_write_failure_fails_closed_and_next_approval_works() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, peerId = "peer-existing", requestId = "request-1", bindingId = bindingId1))
        val backup = File(dir, ProfileBindingStore.FILE_NAME + ".bak")
        val pending = File(dir, ProfileBindingStore.FILE_NAME + ".new")
        backup.writeBytes(File(dir, ProfileBindingStore.FILE_NAME).readBytes())
        assertTrue(pending.mkdir())

        assertFalse(record(store, peerId = "peer-new", requestId = "request-2", bindingId = bindingId2))
        assertNull(store.bindingFor("peer-existing"))
        assertNull(store.bindingFor("peer-new"))
        assertFalse(backup.exists())
        val reopened = ProfileBindingStore(dir)
        assertNull(reopened.bindingFor("peer-existing"))
        assertNull(reopened.bindingFor("peer-new"))
        // No repair mode/UI: next explicit both-approved approval writes fresh state.
        assertTrue(record(reopened, peerId = "peer-new", requestId = "request-3", bindingId = bindingId3))
        assertEquals(bindingId3, ProfileBindingStore(dir).bindingFor("peer-new")!!.bindingId)
    }

    @Test
    fun profile_binding_many_sequential_forgotten_peers_no_lifetime_cap() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        repeat(150) { index ->
            val peerId = "peer-$index"
            val requestId = "request-$index"
            val id = index.toString(16).padStart(32, '0')
            assertTrue(record(store, peerId = peerId, requestId = requestId, bindingId = id))
            assertTrue(store.revokeBinding(peerId))
            assertNull(store.bindingFor(peerId))
        }
        assertNull(ProfileBindingStore(dir).bindingFor("peer-0"))
        // Active count is also not limited to 64; file size bound is the only resource cap.
        repeat(100) { index ->
            val peerId = "active-$index"
            val requestId = "active-request-$index"
            val id = (index + 1).toString(16).padStart(32, '0')
            assertTrue(record(store, peerId = peerId, requestId = requestId, bindingId = id))
        }
        assertNotNull(store.bindingFor("active-0"))
        assertNotNull(store.bindingFor("active-99"))
        assertEquals(bindingIdFor(100), ProfileBindingStore(dir).bindingFor("active-99")!!.bindingId)
    }

    private fun bindingIdFor(index: Int): String = index.toString(16).padStart(32, '0')

    @Test
    fun profile_binding_revokes_on_profile_change_delete_or_lock() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store))

        assertFalse(store.revokeIfLocalProfileChanged(
            "peer-opaque-a",
            ProfileBindingSide.TV,
            profile(4, "Living Room Profile"),
        ))
        assertTrue(store.revokeIfLocalProfileChanged(
            "peer-opaque-a",
            ProfileBindingSide.TV,
            profile(4, "Changed TV Profile"),
        ))
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-2", bindingId = bindingId2))
        assertTrue(store.revokeIfLocalProfileChanged(
            "peer-opaque-a",
            ProfileBindingSide.PHONE,
            profile(9, "Phone Profile"),
        ))
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-3", bindingId = bindingId3))
        assertTrue(store.revokeIfLocalProfileChanged(
            "peer-opaque-a",
            ProfileBindingSide.TV,
            profile(4, "Living Room Profile", locked = true),
        ))
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-4", bindingId = bindingId1))
        assertTrue(store.revokeIfLocalProfileChanged(
            "peer-opaque-a",
            ProfileBindingSide.TV,
            null,
        ))
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))
    }

    @Test
    fun profile_binding_keyed_by_authenticated_peer_not_wire_ref_fixture() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, peerId = "peer-authenticated-a", requestId = "request-a", bindingId = bindingId1))
        assertNotNull(store.bindingFor("peer-authenticated-a"))
        assertNull(store.bindingFor("peer-from-wire-ref"))
        assertFalse(store.revokeIfLocalProfileChanged(
            "peer-from-wire-ref",
            ProfileBindingSide.TV,
            profile(4, "Changed TV Profile"),
        ))
        assertNotNull(store.bindingFor("peer-authenticated-a"))
    }

    @Test
    fun profile_binding_random_id_is_32_lower_hex() {
        val fixed = object : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                for (index in bytes.indices) bytes[index] = (index * 17 + 1).toByte()
            }
        }
        val id = ProfileBindingStore.newBindingId(fixed)
        assertEquals(32, id.length)
        assertTrue(id.matches(Regex("[0-9a-f]{32}")))
        val generated = ProfileBindingStore.newBindingId()
        assertEquals(32, generated.length)
        assertTrue(generated.matches(Regex("[0-9a-f]{32}")))
        assertFalse(generated == ProfileBindingStore.newBindingId())
    }
}
