package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBindingStoreTest {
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
        bindingGen: Long? = 1L,
    ) = ProfileBindingDecision(requestId = requestId, approved = approved, bindingGen = bindingGen)

    private fun record(
        store: ProfileBindingStore,
        peerId: String = "peer-opaque-a",
        requestId: String = "request-1",
        bindingGen: Long = 1L,
        phoneProfile: ProfileSnapshot = profile(2, "Phone Profile"),
        tvProfile: ProfileSnapshot = profile(4, "Living Room Profile"),
        phoneDecision: ProfileBindingDecision = decision(requestId, true, bindingGen),
        tvDecision: ProfileBindingDecision = decision(requestId, true, bindingGen),
    ): Boolean = store.recordApprovedBinding(
        authenticatedPeerId = peerId,
        requestId = requestId,
        bindingGen = bindingGen,
        phoneProfile = phoneProfile,
        tvProfile = tvProfile,
        phoneDecision = phoneDecision,
        tvDecision = tvDecision,
    )

    @Test
    fun profile_binding_round_trip_and_bounds() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertFalse(store.requiresRepair)
        assertFalse(File(dir, ProfileBindingStore.FILE_NAME).exists())

        assertTrue(record(store))
        val stored = store.bindingFor("peer-opaque-a")
        assertNotNull(stored)
        assertEquals("peer-opaque-a", stored!!.peerId)
        assertEquals(2, stored.phoneAccountKeyIndex)
        assertEquals(4, stored.tvAccountKeyIndex)
        assertEquals("Phone Profile", stored.phoneProfileName)
        assertEquals("Living Room Profile", stored.tvProfileName)
        assertEquals(1L, stored.bindingGen)

        val reopened = ProfileBindingStore(dir)
        assertFalse(reopened.requiresRepair)
        assertEquals(stored, reopened.bindingFor("peer-opaque-a"))

        // Positive monotonic TV-issued generations per peer; stale/replayed gens fail.
        assertFalse(record(store, requestId = "request-replay", bindingGen = 1L))
        assertFalse(record(
            store,
            requestId = "request-zero",
            bindingGen = 0L,
            phoneDecision = decision("request-zero", true, 0L),
            tvDecision = decision("request-zero", true, 0L),
        ))
        assertFalse(record(
            store,
            requestId = "request-negative",
            bindingGen = -1L,
            phoneDecision = decision("request-negative", true, -1L),
            tvDecision = decision("request-negative", true, -1L),
        ))
        assertTrue(record(
            store,
            requestId = "request-2",
            bindingGen = 2L,
            tvProfile = profile(4, "Living Room Profile v2"),
        ))
        assertEquals(2L, store.bindingFor("peer-opaque-a")!!.bindingGen)
        assertFalse(record(store, requestId = "request-stale", bindingGen = 1L))

        // UTF-8 byte bounds for profile names (not character count).
        val maxMultibyte = "\u4f60".repeat(85) + "a" // 256 bytes
        assertEquals(256, maxMultibyte.toByteArray(Charsets.UTF_8).size)
        assertTrue(record(
            store,
            peerId = "peer-bounds-ok",
            requestId = "request-bounds-ok",
            phoneProfile = profile(3, maxMultibyte),
            tvProfile = profile(5, "n".repeat(256)),
        ))
        assertFalse(record(
            store,
            peerId = "peer-bounds-over",
            requestId = "request-bounds-over",
            phoneProfile = profile(3, maxMultibyte + "a"),
            tvProfile = profile(5, "TV Profile"),
        ))
        assertFalse(record(
            store,
            peerId = "peer-bounds-over-unicode",
            requestId = "request-bounds-over-unicode",
            phoneProfile = profile(3, "\u4f60".repeat(86)),
            tvProfile = profile(5, "TV Profile"),
        ))

        // Request ids are opaque ASCII <=128; peer ids stay bounded text for identity compat.
        val maxRequestId = "r".repeat(128)
        assertTrue(record(store, peerId = "peer-exact128", requestId = maxRequestId))
        val maxPeerId = "p".repeat(256)
        assertTrue(record(store, peerId = maxPeerId, requestId = "request-peer-max"))
        assertTrue(record(
            store,
            peerId = "peer with space \u4f60",
            requestId = "request-peer-unicode-space",
            phoneProfile = profile(2, "Kids: A"),
            tvProfile = profile(4, "The www Show"),
        ))
        assertFalse(record(store, peerId = "p".repeat(257), requestId = "request-peer-too-long"))
        assertFalse(record(store, peerId = "peer-request-long", requestId = "r".repeat(129)))
        assertFalse(record(store, peerId = "peer-request-nonascii", requestId = "request-\u4f60"))
        assertFalse(record(store, peerId = "", requestId = "request-blank-peer"))
        assertFalse(record(store, peerId = "peer-blank-request", requestId = ""))
        assertFalse(record(store, peerId = "peer\nid", requestId = "request-peer-newline"))
        assertFalse(record(store, peerId = "peer\u202Eid", requestId = "request-peer-bidi"))
        assertFalse(record(
            store,
            peerId = "peer-negative-index",
            requestId = "request-negative-index",
            phoneProfile = profile(-1, "Phone Profile"),
        ))
        assertFalse(record(
            store,
            peerId = "peer-locked-profile",
            requestId = "request-locked-profile",
            tvProfile = profile(4, "Living Room Profile", locked = true),
        ))

        // Controls, bidi/format characters, and line/paragraph separators are rejected.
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
                phoneProfile = profile(2, badName),
            ))
        }

        // Capacity bound: existing peers can be replaced, new peers beyond max fail closed.
        val existingPeers = listOf(
            "peer-opaque-a",
            "peer-bounds-ok",
            "peer-exact128",
            maxPeerId,
            "peer with space \u4f60",
        )
        repeat(ProfileBindingBounds.MAX_BINDINGS - existingPeers.size) { index ->
            assertTrue(record(
                store,
                peerId = "peer-fill-$index",
                requestId = "request-fill-$index",
            ))
        }
        assertFalse(record(store, peerId = "peer-over-capacity", requestId = "request-over-capacity"))
        assertNull(store.bindingFor("peer-over-capacity"))
        assertTrue(record(store, requestId = "request-replace-at-capacity", bindingGen = 3L))
        assertEquals(3L, store.bindingFor("peer-opaque-a")!!.bindingGen)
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
        assertTrue(wrongDigestStore.requiresRepair)
        assertNull(wrongDigestStore.bindingFor("peer-opaque-a"))
        assertEquals(
            ProfileBindingInvalidationResult.UNCHANGED,
            wrongDigestStore.invalidateBinding("peer-opaque-a"),
        )
        // Corrupt state requires explicit repair policy; recording is blocked and
        // must not implicitly reset generation high-water marks.
        assertFalse(record(wrongDigestStore, requestId = "request-repair", bindingGen = 2L))
        assertTrue(wrongDigestStore.requiresRepair)
        assertNull(wrongDigestStore.bindingFor("peer-opaque-a"))

        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val garbageStore = ProfileBindingStore(dir)
        assertTrue(garbageStore.requiresRepair)
        assertNull(garbageStore.bindingFor("peer-opaque-a"))

        file.writeBytes(ByteArray(0))
        val emptyStore = ProfileBindingStore(dir)
        assertTrue(emptyStore.requiresRepair)
        assertNull(emptyStore.bindingFor("peer-opaque-a"))

        val oversizeDir = directory()
        assertTrue(record(ProfileBindingStore(oversizeDir)))
        RandomAccessFile(File(oversizeDir, ProfileBindingStore.FILE_NAME), "rw").use { raf ->
            raf.setLength(ProfileBindingStore.MAX_FILE_BYTES.toLong() + 1L)
        }
        val oversizeStore = ProfileBindingStore(oversizeDir)
        assertTrue(oversizeStore.requiresRepair)
        assertNull(oversizeStore.bindingFor("peer-opaque-a"))
        assertEquals(
            ProfileBindingInvalidationResult.UNCHANGED,
            oversizeStore.invalidateBinding("peer-opaque-a"),
        )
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
                phoneDecision = decision("phone-declined", approved = false, bindingGen = null),
                tvDecision = decision("phone-declined", approved = true, bindingGen = 1L),
            ),
            "tv-declined" to record(
                store,
                requestId = "tv-declined",
                phoneDecision = decision("tv-declined", approved = true, bindingGen = 1L),
                tvDecision = decision("tv-declined", approved = false, bindingGen = null),
            ),
            "both-declined" to record(
                store,
                requestId = "both-declined",
                phoneDecision = decision("both-declined", approved = false, bindingGen = null),
                tvDecision = decision("both-declined", approved = false, bindingGen = null),
            ),
            "phone-request-mismatch" to record(
                store,
                requestId = "expected-request",
                phoneDecision = decision("other-request", approved = true, bindingGen = 1L),
                tvDecision = decision("expected-request", approved = true, bindingGen = 1L),
            ),
            "tv-request-mismatch" to record(
                store,
                requestId = "expected-request",
                phoneDecision = decision("expected-request", approved = true, bindingGen = 1L),
                tvDecision = decision("other-request", approved = true, bindingGen = 1L),
            ),
            "missing-phone-gen" to record(
                store,
                phoneDecision = decision("request-1", approved = true, bindingGen = null),
            ),
            "missing-tv-gen" to record(
                store,
                tvDecision = decision("request-1", approved = true, bindingGen = null),
            ),
            "mismatched-phone-gen" to record(
                store,
                phoneDecision = decision("request-1", approved = true, bindingGen = 2L),
            ),
            "mismatched-tv-gen" to record(
                store,
                tvDecision = decision("request-1", approved = true, bindingGen = 2L),
            ),
            "zero-generation" to record(
                store,
                requestId = "zero",
                bindingGen = 0L,
                phoneDecision = decision("zero", approved = true, bindingGen = 0L),
                tvDecision = decision("zero", approved = true, bindingGen = 0L),
            ),
            "negative-generation" to record(
                store,
                requestId = "negative",
                bindingGen = -1L,
                phoneDecision = decision("negative", approved = true, bindingGen = -1L),
                tvDecision = decision("negative", approved = true, bindingGen = -1L),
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
        assertTrue(record(store, requestId = "approved", bindingGen = 1L))
        assertFalse(record(
            store,
            requestId = "cancel",
            bindingGen = 2L,
            phoneDecision = decision("cancel", approved = false, bindingGen = null),
            tvDecision = decision("cancel", approved = true, bindingGen = 2L),
        ))
        assertEquals(1L, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingGen)

        // Cancellation fixtures never create a new peer binding.
        assertFalse(record(
            store,
            peerId = "peer-cancel-only",
            requestId = "cancel-only",
            phoneDecision = decision("cancel-only", approved = false, bindingGen = null),
            tvDecision = decision("cancel-only", approved = false, bindingGen = null),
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
                "bindingGen",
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

        val files = dir.list().orEmpty().toSet()
        assertEquals(setOf(ProfileBindingStore.FILE_NAME), files)
        assertEquals(ProfileBindingStore.FILE_NAME, "handoff-bindings.bin")
    }

    @Test
    fun profile_binding_invalidates_on_profile_change_delete_or_lock() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store))

        assertEquals(
            ProfileBindingInvalidationResult.UNCHANGED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Living Room Profile"),
            ),
        )
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Changed TV Profile"),
            ),
        )
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-2", bindingGen = 2L))
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.PHONE,
                profile(9, "Phone Profile"),
            ),
        )
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-3", bindingGen = 3L))
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Living Room Profile", locked = true),
            ),
        )
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))

        assertTrue(record(store, requestId = "rebind-4", bindingGen = 4L))
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                null,
            ),
        )
        assertNull(ProfileBindingStore(dir).bindingFor("peer-opaque-a"))
        assertEquals(
            ProfileBindingInvalidationResult.UNCHANGED,
            store.invalidateBinding("peer-opaque-a"),
        )
    }

    @Test
    fun profile_binding_keyed_by_authenticated_peer_not_wire_ref_fixture() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, peerId = "peer-authenticated-a", requestId = "request-a", bindingGen = 1L))
        assertNotNull(store.bindingFor("peer-authenticated-a"))
        assertNull(store.bindingFor("peer-from-wire-ref"))
        assertEquals(
            ProfileBindingInvalidationResult.UNCHANGED,
            store.invalidateIfLocalProfileChanged(
                "peer-from-wire-ref",
                ProfileBindingSide.TV,
                profile(4, "Changed TV Profile"),
            ),
        )
        assertNotNull(store.bindingFor("peer-authenticated-a"))
    }

    @Test
    fun profile_binding_tombstone_rejects_replayed_generation_after_reload() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, requestId = "request-1", bindingGen = 1L))
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Changed TV Profile"),
            ),
        )
        assertNull(store.bindingFor("peer-opaque-a"))

        val reopened = ProfileBindingStore(dir)
        assertFalse(reopened.requiresRepair)
        assertNull(reopened.bindingFor("peer-opaque-a"))
        // Old approval pair/generation must not resurrect after invalidation + reload.
        assertFalse(record(reopened, requestId = "request-1", bindingGen = 1L))
        assertFalse(record(reopened, requestId = "request-replay", bindingGen = 1L))
        assertNull(reopened.bindingFor("peer-opaque-a"))
        // Future TV-issued positive generation with explicit dual approval is accepted.
        assertTrue(record(reopened, requestId = "request-2", bindingGen = 2L))
        assertEquals(2L, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingGen)

        // Direct invalidation also retains a high-water tombstone across reload.
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            reopened.invalidateBinding("peer-opaque-a"),
        )
        val reopenedAgain = ProfileBindingStore(dir)
        assertNull(reopenedAgain.bindingFor("peer-opaque-a"))
        assertFalse(record(reopenedAgain, requestId = "request-2", bindingGen = 2L))
        assertTrue(record(reopenedAgain, requestId = "request-3", bindingGen = 3L))
        assertEquals(3L, ProfileBindingStore(dir).bindingFor("peer-opaque-a")!!.bindingGen)
    }

    @Test
    fun profile_binding_invalidation_persist_failure_fails_closed() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, requestId = "request-1", bindingGen = 1L))
        val pending = File(dir, ProfileBindingStore.FILE_NAME + ".new")
        assertTrue(pending.mkdir())

        assertEquals(
            ProfileBindingInvalidationResult.FAILED_CLOSED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Changed TV Profile"),
            ),
        )
        assertNull("failed invalidation must not leave binding usable", store.bindingFor("peer-opaque-a"))
        assertTrue(store.requiresRepair)
        assertFalse(record(store, requestId = "request-old", bindingGen = 1L))
        assertNull(store.bindingFor("peer-opaque-a"))

        assertFalse(record(store, requestId = "request-new-while-failed", bindingGen = 2L))
        assertNull(store.bindingFor("peer-opaque-a"))

        val reopened = ProfileBindingStore(dir)
        assertTrue("reload of failed invalidation requires repair", reopened.requiresRepair)
        assertNull(reopened.bindingFor("peer-opaque-a"))
        assertFalse(record(reopened, requestId = "request-old-after-reload", bindingGen = 1L))
        assertFalse(record(reopened, requestId = "request-new-after-reload", bindingGen = 2L))
        assertTrue(reopened.requiresRepair)
        assertNull(reopened.bindingFor("peer-opaque-a"))

        if (pending.exists()) pending.delete()
    }

    @Test
    fun profile_binding_tombstone_bounds_and_counter_overflow_fail_closed() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        val peerIds = (0 until ProfileBindingBounds.MAX_TRACKED_PEERS).map { "capacity-peer-$it" }
        peerIds.forEachIndexed { index, peerId ->
            assertTrue(record(
                store,
                peerId = peerId,
                requestId = "capacity-request-$index",
                bindingGen = 1L,
            ))
            assertEquals(1L, store.bindingFor(peerId)!!.bindingGen)
        }

        // 65th unique peer is rejected before persist; all 64 known records survive.
        assertFalse(record(
            store,
            peerId = "capacity-peer-overflow",
            requestId = "capacity-request-overflow",
            bindingGen = 1L,
        ))
        assertNull(store.bindingFor("capacity-peer-overflow"))
        peerIds.forEach { peerId -> assertNotNull(store.bindingFor(peerId)) }

        // Invalidating an existing peer replaces binding with tombstone: union stays 64.
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            store.invalidateBinding(peerIds.first()),
        )
        assertNull(store.bindingFor(peerIds.first()))
        assertNotNull(store.bindingFor(peerIds.last()))
        assertFalse(record(
            store,
            peerId = "capacity-peer-overflow",
            requestId = "capacity-request-overflow-2",
            bindingGen = 2L,
        ))
        assertNull(store.bindingFor("capacity-peer-overflow"))

        val reopened = ProfileBindingStore(dir)
        assertFalse(reopened.requiresRepair)
        assertNull(reopened.bindingFor(peerIds.first()))
        assertFalse(record(
            reopened,
            peerId = peerIds.first(),
            requestId = "capacity-request-0",
            bindingGen = 1L,
        ))
        assertTrue(record(
            reopened,
            peerId = peerIds.first(),
            requestId = "capacity-request-0-new",
            bindingGen = 2L,
        ))
        assertEquals(2L, reopened.bindingFor(peerIds.first())!!.bindingGen)
        assertNotNull(reopened.bindingFor(peerIds.last()))

        val maxDir = directory()
        val maxStore = ProfileBindingStore(maxDir)
        assertTrue(record(
            maxStore,
            peerId = "peer-max-gen",
            requestId = "max-gen-request",
            bindingGen = Long.MAX_VALUE,
            phoneDecision = decision("max-gen-request", true, Long.MAX_VALUE),
            tvDecision = decision("max-gen-request", true, Long.MAX_VALUE),
        ))
        assertEquals(
            ProfileBindingInvalidationResult.REMOVED,
            maxStore.invalidateBinding("peer-max-gen"),
        )
        val maxReopened = ProfileBindingStore(maxDir)
        assertNull(maxReopened.bindingFor("peer-max-gen"))
        assertFalse(record(
            maxReopened,
            peerId = "peer-max-gen",
            requestId = "max-gen-replay",
            bindingGen = Long.MAX_VALUE,
            phoneDecision = decision("max-gen-replay", true, Long.MAX_VALUE),
            tvDecision = decision("max-gen-replay", true, Long.MAX_VALUE),
        ))
        assertFalse(record(
            maxReopened,
            peerId = "peer-max-gen",
            requestId = "max-gen-negative",
            bindingGen = -1L,
            phoneDecision = decision("max-gen-negative", true, -1L),
            tvDecision = decision("max-gen-negative", true, -1L),
        ))
        assertNull(maxReopened.bindingFor("peer-max-gen"))
    }

    @Test
    fun profile_binding_backup_cannot_revive_invalidated_binding() {
        val dir = directory()
        val store = ProfileBindingStore(dir)
        assertTrue(record(store, requestId = "request-1", bindingGen = 1L))
        val file = File(dir, ProfileBindingStore.FILE_NAME)
        val backup = File(dir, ProfileBindingStore.FILE_NAME + ".bak")
        backup.writeBytes(file.readBytes())

        val pending = File(dir, ProfileBindingStore.FILE_NAME + ".new")
        assertTrue(pending.mkdir())
        assertEquals(
            ProfileBindingInvalidationResult.FAILED_CLOSED,
            store.invalidateIfLocalProfileChanged(
                "peer-opaque-a",
                ProfileBindingSide.TV,
                profile(4, "Changed TV Profile"),
            ),
        )
        assertNull(store.bindingFor("peer-opaque-a"))
        assertTrue(store.requiresRepair)
        assertFalse(backup.exists())
        val reopened = ProfileBindingStore(dir)
        assertTrue(reopened.requiresRepair)
        assertNull(reopened.bindingFor("peer-opaque-a"))
        if (pending.exists()) pending.delete()
    }

}
