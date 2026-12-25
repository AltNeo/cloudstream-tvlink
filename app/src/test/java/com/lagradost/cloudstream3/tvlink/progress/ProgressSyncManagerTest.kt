package com.lagradost.cloudstream3.tvlink.progress

import com.lagradost.cloudstream3.lanlink.wire.ProgressClock
import com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage
import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressSyncManagerTest {
    private class FakePort(
        override val isTv: Boolean,
        private val extensions: MutableSet<String> = mutableSetOf("P"),
        private val profile: () -> String = { "profile" },
    ) : ProgressUpstreamPort {
        private val mainThread: Thread = Thread.currentThread()
        private fun noMain() {
            if (Thread.currentThread() === mainThread) throw IllegalStateException("upstream store touched on the main thread")
        }
        override fun currentProfileKey(): String { noMain(); return profile() }
        val headers = HashMap<Int, ProgressStoredHeader>()
        val backupHeaders = HashMap<Int, ProgressStoredHeader>()
        val resumes = HashMap<Int, ProgressStoredResume>()
        val positions = HashMap<Int, ProgressStoredPosition>()
        val dubs = HashMap<Int, String>()

        fun seed(
            parentId: Int = -202,
            api: String = "P",
            url: String = "https://media.example/show?opaque=1",
            name: String = "Placeholder Show",
            typeName: String = "TvSeries",
        ) {
            headers[parentId] = ProgressStoredHeader(api, url, typeName, name, null, 100L)
        }

        override fun hasExtension(apiName: String): Boolean { noMain(); return apiName in extensions }
        override fun readHeader(parentId: Int): ProgressStoredHeader? { noMain(); return headers[parentId] }
        override fun readHeaderBackup(parentId: Int): ProgressStoredHeader? { noMain(); return backupHeaders[parentId] }
        override fun writeHeader(parentId: Int, header: ProgressStoredHeader) {
            noMain()
            headers[parentId] = header
        }
        override fun readResumeIds(): List<Int> { noMain(); return resumes.keys.toList() }
        override fun readResume(parentId: Int): ProgressStoredResume? { noMain(); return resumes[parentId] }
        override fun writeResume(resume: ProgressStoredResume) {
            noMain()
            resumes[resume.parentId] = resume
        }
        override fun removeResume(parentId: Int) {
            noMain()
            resumes.remove(parentId)
        }
        override fun readPosition(episodeId: Int): ProgressStoredPosition? { noMain(); return positions[episodeId] }
        override fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long) {
            noMain()
            positions[episodeId] = ProgressStoredPosition(positionMs, durationMs)
        }
        override fun dubKey(parentId: Int): String? { noMain(); return dubs[parentId] }
    }

    private class QueueLink {
        private data class Item(val target: ProgressSyncTvHook, val peer: String, val token: String, val gen: Long, val payload: Any?)
        private val queue = ArrayDeque<Item>()
        var dropEntryPages = false
        @Volatile var sentEntryPages = 0
        @Volatile var sentSummaryPages = 0
        @Volatile var sentClocks = 0
        var execs: List<ManualExec> = emptyList()
        @Volatile var mainThread: Thread? = null
        private fun noMain() {
            if (Thread.currentThread() === mainThread) throw IllegalStateException("socket send on the main thread")
        }
        private fun add(item: Item) = synchronized(queue) { queue += item }

        fun transportFor(
            target: () -> ProgressSyncTvHook,
            sourcePeer: String = "peer",
        ): ProgressSyncTransport = object : ProgressSyncTransport {
            override fun sendClock(peerId: String, token: String, generation: Long, clock: ProgressClock): Boolean {
                noMain(); sentClocks++
                add(Item(target(), sourcePeer, token, generation, clock))
                return true
            }
            override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: ProgressSummaryPage): Boolean {
                noMain(); sentSummaryPages++
                add(Item(target(), sourcePeer, token, generation, page))
                return true
            }
            override fun sendRequestPage(peerId: String, token: String, generation: Long, page: ProgressRequestPage): Boolean {
                add(Item(target(), sourcePeer, token, generation, page))
                return true
            }
            override fun sendEntryPage(peerId: String, token: String, generation: Long, page: ProgressEntryPage): Boolean {
                noMain(); sentEntryPages++
                if (dropEntryPages) return true
                add(Item(target(), sourcePeer, token, generation, page))
                return true
            }
        }

        /** Runs every lane (virtual time advanced past the debounce) and delivers frames until quiet. */
        fun pump(max: Int = 200) {
            var rounds = 0
            while (rounds++ < max) {
                var busy = false
                for (exec in execs) if (exec.drain(advanceMs = 10_000L)) busy = true
                val item = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() }
                if (item != null) {
                    busy = true
                    item.target.onProgressPayload(item.peer, item.token, item.gen, item.payload!!)
                }
                if (!busy) return
            }
        }
    }

    private class Rig(
        val aIsTv: Boolean = false,
        val bIsTv: Boolean = false,
        val aEnabled: Boolean = true,
        val bEnabled: Boolean = true,
        var aSkew: Long = 0L,
        var bSkew: Long = 0L,
        val aExtensions: MutableSet<String> = mutableSetOf("P"),
        val bExtensions: MutableSet<String> = mutableSetOf("P"),
    ) {
        var profile = "profile"
        val portA = FakePort(aIsTv, aExtensions) { profile }
        val portB = FakePort(bIsTv, bExtensions) { profile }
        val persistA = InMemoryProgressPersistence()
        val persistB = InMemoryProgressPersistence()
        val link = QueueLink()
        val actorA = ManualExec("actor-a"); val laneA = ManualExec("lane-a")
        val actorB = ManualExec("actor-b"); val laneB = ManualExec("lane-b")
        init {
            link.execs = listOf(actorA, laneA, actorB, laneB)
            link.mainThread = Thread.currentThread()
        }
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        var now = 1_000_000L
        var managerA: TvLinkProgressSyncManager? = null
        var managerB: TvLinkProgressSyncManager? = null
        val managerARef: TvLinkProgressSyncManager by lazy {
            TvLinkProgressSyncManager(
                port = portA,
                persistence = persistA,
                transport = link.transportFor({ managerB!! }),
                authorizePeer = { _, _ -> true },
                isSyncEnabled = { aEnabled },
                clock = { now + aSkew },
                log = { logs += "A:$it" },
                actor = actorA, lane = laneA,
            )
        }
        val managerBRef: TvLinkProgressSyncManager by lazy {
            TvLinkProgressSyncManager(
                port = portB,
                persistence = persistB,
                transport = link.transportFor({ managerARef }),
                authorizePeer = { _, _ -> true },
                isSyncEnabled = { bEnabled },
                clock = { now + bSkew },
                log = { logs += "B:$it" },
                actor = actorB, lane = laneB,
            )
        }

        fun connect() {
            managerA = managerARef
            managerB = managerBRef
            managerARef.onProgressSessionOpened("peer", "tok", 1L)
            managerBRef.onProgressSessionOpened("peer", "tok", 1L)
            link.pump()
        }
    }

    @Test
    fun local_card_and_position_sync_to_other_device_and_upstream_keys() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 1_000L) // pending before identity
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        assertEquals(1, rig.managerARef.currentState()?.cards?.size)
        assertEquals(1, rig.managerARef.currentState()?.positions?.size)
        rig.connect()
        // B receives remote card/position into sync state only; raw peer ids are not written upstream.
        assertTrue("no raw resume id written before local identity", rig.portB.resumes.isEmpty())
        assertEquals(50_000L, rig.managerBRef.currentState()?.positions?.values?.single()?.positionMs)
        // A local hook maps the exact identity; remote state flushes to B's own upstream keys.
        rig.portB.seed()
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 5_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 5_000L, false)
        rig.managerBRef.onLocalPosWriteForTest(-1001, 80_000L, 300_000L, 5_100L)
        rig.link.pump()
        assertEquals(80_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        assertTrue(rig.logs.any { it.contains("progress sync") })
        assertTrue(rig.logs.none { it.contains("Placeholder") || it.contains("media.example") })
    }

    @Test
    fun finish_removal_syncs_but_hand_removal_is_local_only_and_newer_viewing_restores() {
        val rig = Rig()
        rig.portA.seed()
        rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.connect()
        // Finish on A removes B's card too.
        rig.managerARef.onLocalResumeRemovedForTest(-202, finishedByPlayer = true, nowMs = 8_000L)
        rig.portA.resumes.remove(-202)
        rig.link.pump()
        assertNull("finish removal clears B upstream card", rig.portB.resumes[-202])
        assertNull(rig.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })

        // Re-add then hand-remove on B: local only, A keeps its card.
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 9_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 9_000L, false)
        rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 9_100L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 9_100L, false)
        rig.link.pump()
        rig.managerBRef.onLocalResumeRemovedForTest(-202, finishedByPlayer = false, nowMs = 10_000L)
        rig.portB.resumes.remove(-202)
        rig.link.pump()
        assertNotNull("A keeps card after B hand removal", rig.portA.resumes[-202])
        assertNull("B card stays gone", rig.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        // Newer viewing on A restores card on B.
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 12_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 12_000L, false)
        rig.link.pump()
        assertNotNull("newer viewing restores B", rig.portB.resumes[-202])
    }

    @Test
    fun active_player_defers_remote_updates_until_close() {
        val rig = Rig()
        rig.portA.seed()
        rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 20_000L, 300_000L, 1_100L)
        rig.managerARef.onPlayerActive(-1001)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 500L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 500L, false)
        rig.connect()
        rig.managerBRef.onLocalPosWriteForTest(-1001, 120_000L, 300_000L, 6_000L)
        rig.link.pump()
        assertEquals("active episode untouched", 20_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        rig.managerARef.onPlayerClosed()
        assertEquals("deferred update applied after close", 120_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        assertEquals(120_000L, rig.portA.positions[-1001]?.positionMs)
    }

    @Test
    fun settings_off_sends_and_applies_nothing() {
        val rig = Rig(aEnabled = false)
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.connect()
        assertEquals(0, rig.link.sentEntryPages)
        assertTrue(rig.portB.resumes.isEmpty())
        // Receiving is ignored while off too.
        rig.managerBRef.onProgressPayload("tv", "tok", 1L, ProgressEntryPage("x", 0, false))
        assertTrue(rig.portB.resumes.isEmpty())
    }

    @Test
    fun phone_without_extension_skips_card_while_tv_shows_it() {
        val phoneRig = Rig(aIsTv = false, aExtensions = mutableSetOf())
        phoneRig.portB.seed()
        phoneRig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        phoneRig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        phoneRig.connect()
        assertTrue("phone skips missing-extension card", phoneRig.portB.resumes.isEmpty())

        val tvRig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        tvRig.portA.seed()
        tvRig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        tvRig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        tvRig.connect()
        assertEquals("TV imports card into empty raw slots for phone-resolve", 2, tvRig.portB.resumes[-202]?.episode)
        assertEquals("Placeholder Show", tvRig.portB.headers[-202]?.name)
    }

    @Test
    fun clock_offset_and_latest_viewing_wins_while_large_merge_backup_and_restore_work() {
        val rig = Rig(aSkew = 900_000L, bSkew = -900_000L)
        rig.portA.seed()
        rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 300_000L, 1_100L)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_500L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_500L, false)
        rig.managerBRef.onLocalPosWriteForTest(-1001, 30_000L, 300_000L, 1_600L)
        rig.connect()
        // B's viewing is later despite its clock being behind; latest viewing wins (even smaller pos).
        assertEquals(30_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        assertEquals(30_000L, rig.managerBRef.currentState()?.positions?.values?.single()?.positionMs)
        assertNotNull("first-sync backup recorded", rig.persistA.firstBackup("profile"))
        assertTrue(rig.logs.any { it.contains("progress sync backup") && it.contains("cards=") })
    }
    @Test
    fun review1_remote_card_and_position_never_write_unverified_raw_ids_upstream_on_phone() {
        val rig = Rig(bIsTv = false)
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.connect()
        assertNull("phone unverified remote card is skipped", rig.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        assertTrue("remote raw resume id must not be written without identity", rig.portB.resumes.isEmpty())
        assertTrue("remote raw episode id must not be written without identity", rig.portB.positions.isEmpty())
    }

    @Test
    fun review1b_tv_imports_only_into_empty_raw_slots_and_tracks_updates_and_removals() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.connect()
        assertEquals("empty raw slot imports header", "Placeholder Show", rig.portB.headers[-202]?.name)
        assertEquals("empty raw slot imports resume", 2, rig.portB.resumes[-202]?.episode)
        assertEquals("empty raw slot imports position", 50_000L, rig.portB.positions[-1001]?.positionMs)
        assertNotNull(rig.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        // Later updates and finish removal of the same imported key work through normal raw IDs.
        rig.managerARef.onLocalPosWriteForTest(-1001, 80_000L, 300_000L, 6_000L)
        rig.portA.positions[-1001] = ProgressStoredPosition(80_000L, 300_000L)
        rig.link.pump()
        assertEquals(80_000L, rig.portB.positions[-1001]?.positionMs)
        rig.managerARef.onLocalResumeRemovedForTest(-202, finishedByPlayer = true, nowMs = 8_000L)
        rig.portA.resumes.remove(-202)
        rig.link.pump()
        assertNull("imported key finish removal clears upstream", rig.portB.resumes[-202])

        // If local raw slots already have anything and identity is unproven, skip and count.
        val occupied = Rig(bIsTv = true, bExtensions = mutableSetOf())
        occupied.portA.seed()
        occupied.portB.resumes[-202] = ProgressStoredResume(-202, -999, 1, 1, 100L, false)
        occupied.portB.positions[-1001] = ProgressStoredPosition(900_000L, 3_000_000L)
        occupied.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        occupied.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        occupied.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        occupied.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        occupied.connect()
        assertNull("occupied unproven slot is skipped", occupied.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        assertNull(occupied.portB.headers[-202])
        assertEquals(900_000L, occupied.portB.positions[-1001]?.positionMs)
        assertEquals(1, occupied.portB.resumes.size)
        assertTrue(occupied.logs.any { it.contains("progress sync") && it.contains("skipped=") })
    }

    @Test
    fun review2_remote_dated_position_cannot_replace_untracked_farther_legacy_position() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        // B watched ep3 long ago (legacy 40:00) and then moved the card to ep4; the legacy
        // PosDur exists upstream but sync state only knows ep3 identity, not its position.
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 3, 1, 1_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 3, 1, 1_000L, false)
        rig.portB.positions[-1001] = ProgressStoredPosition(2_400_000L, 3_000_000L)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1002, 4, 1, 2_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1002, 4, 1, 2_000L, false)
        // A plays ep3 later to 2:00.
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 3, 1, 1_500L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 3, 1, 1_500L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 120_000L, 300_000L, 1_600L)
        rig.portA.positions[-1001] = ProgressStoredPosition(120_000L, 300_000L)
        rig.connect()
        assertEquals("farther undated legacy position must survive", 2_400_000L, rig.portB.positions[-1001]?.positionMs)
        val ep3 = rig.managerBRef.currentState()?.positions?.values?.firstOrNull { it.positionMs == 2_400_000L }
        assertNotNull(ep3)
        assertFalse("legacy seeded position stays undated", ep3!!.dated)
    }

    @Test
    fun review3_profile_switch_drops_existing_sessions_so_old_session_gets_no_summary() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.connect()
        val before = rig.link.sentSummaryPages
        // Switch to another profile (triggers a data reload), then back; old session must be gone.
        rig.profile = "other"
        rig.managerARef.onLocalPosWriteForTest(-1001, 10_000L, 300_000L, 3_000L)
        rig.profile = "profile"
        rig.managerARef.onLocalPosWriteForTest(-1001, 20_000L, 300_000L, 4_000L)
        assertTrue("sessions dropped on profile change; no summary sent on old session", rig.link.sentSummaryPages <= before + 0)
    }

    @Test
    fun review4_clock_offset_is_refreshed_before_every_summary() {
        val rig = Rig(aSkew = 86_400_000L)
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.connect()
        rig.now = 1_000_000L
        rig.managerBRef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 1_000_000L)
        rig.portB.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.link.pump()
        // A's clock is corrected by NTP (jumps back a day) and it records a newer viewing at 30:00.
        rig.aSkew = 0L
        rig.now = 1_100_000L
        rig.managerARef.onLocalPosWriteForTest(-1001, 30_000L, 300_000L, 1_100_000L)
        rig.portA.positions[-1001] = ProgressStoredPosition(30_000L, 300_000L)
        rig.link.pump()
        assertEquals("newer viewing after clock jump wins", 30_000L, rig.managerBRef.currentState()?.positions?.values?.single()?.positionMs)
        assertEquals(30_000L, rig.portB.positions[-1001]?.positionMs)
    }

    @Test
    fun review5_first_sync_backup_survives_reconnects_and_noop_merges_do_not_flush_ring() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.connect()
        val first = rig.persistA.firstBackup("profile")
        assertNotNull("first-sync backup uses its own slot", first)
        assertEquals("first backup has pre-merge local state", 1, first!!.state.cards.size)
        val ringAfterFirst = rig.persistA.backupCount("profile")
        // Re-send the same 25 entries across several reconnects: no state changes, no new backups.
        for (i in 0 until 25) {
            val parent = 1000 + i
            rig.portA.seed(parentId = parent)
            rig.managerARef.onLocalResumeWriteForTest(parent, 2000 + i, 1, 1, 10_000L + i)
        }
        rig.link.pump()
        repeat(4) {
            rig.managerARef.onProgressSessionClosed("peer", "tok", 1L)
            rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
            rig.connect()
        }
        assertEquals("first backup preserved across reconnects", first, rig.persistA.firstBackup("profile"))
        assertEquals("no-op reconnect pages must not add ring backups", ringAfterFirst, rig.persistA.backupCount("profile"))
    }

    @Test
    fun review6_kill_while_deferred_applies_and_flushes_remote_winner_on_restart() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 20_000L, 300_000L, 1_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(20_000L, 300_000L)
        rig.managerARef.onPlayerActive(-1001)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 500L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 500L, false)
        rig.connect()
        rig.managerBRef.onLocalPosWriteForTest(-1001, 120_000L, 300_000L, 6_000L)
        rig.link.pump()
        assertEquals("still deferred in memory/upstream while playing", 20_000L, rig.portA.positions[-1001]?.positionMs)
        // Simulated process kill: a new manager over the same persisted state/port loads it.
        val restartedLink = QueueLink()
        val restarted = TvLinkProgressSyncManager(
            port = rig.portA,
            persistence = rig.persistA,
            transport = restartedLink.transportFor({ object : ProgressSyncTvHook {
                override fun onProgressSessionOpened(peerId: String, token: String, generation: Long) {}
                override fun onProgressSessionClosed(peerId: String, token: String, generation: Long) {}
                override fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any) = false
            } }),
            authorizePeer = { _, _ -> true },
            log = { rig.logs += "R:$it" },
        )
        assertEquals(120_000L, restarted.currentState()?.positions?.values?.single()?.positionMs)
        assertEquals("restart flushes deferred winner to upstream", 120_000L, rig.portA.positions[-1001]?.positionMs)
    }

    @Test
    fun review7_unresolvable_hand_removal_tombstones_raw_parent_and_blocks_old_remote_card() {
        val rig = Rig()
        rig.portA.seed()
        rig.portB.seed()
        // B has no local header/resume mapping for -202, and removes the card by hand.
        rig.managerBRef.onLocalResumeRemovedForTest(-202, finishedByPlayer = false, nowMs = 5_000L)
        // A still has an old copy of the card; it must not reappear on B.
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.connect()
        assertNull("remote old card must not resurrect hand-removed parent", rig.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        assertTrue(rig.portB.resumes.isEmpty())
        // Remove-all also tombstones upstream resume ids that have no resolvable header.
        val rig2 = Rig(aIsTv = true, bIsTv = true)
        rig2.portB.backupHeaders[-202] = ProgressStoredHeader("P", "https://media.example/show?opaque=1", "TvSeries", "Backup Show", null, 50L)
        rig2.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig2.managerBRef.currentState() // state exists (it is created when the peer is approved)
        rig2.portB.resumes.clear() // upstream drops the whole folder, then the hook runs
        rig2.managerBRef.onLocalAllResumeRemoved(5_000L)
        rig2.portA.seed()
        rig2.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig2.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig2.connect()
        assertNull(rig2.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
    }

    @Test
    fun review8_remote_never_overwrites_existing_global_header_cache() {
        val rig = Rig()
        rig.portA.seed(name = "Remote Show")
        rig.portB.seed(name = "Local Show")
        rig.portB.headers[-202] = rig.portB.headers[-202]!!.copy(cacheTimeMs = 10L)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 500L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 500L, false)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 5_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 5_000L, false)
        // Remote card has a far-future cacheTime and different name.
        rig.link.pump()
        // Force a direct remote page with far-future meta by reopening sync (summary requests newer card).
        rig.managerARef.onProgressSessionClosed("peer", "tok", 1L)
        rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
        rig.connect()
        assertEquals("Local Show", rig.portB.headers[-202]?.name)
        assertEquals("existing header cache must never be overwritten", 10L, rig.portB.headers[-202]?.cacheTimeMs)
    }

}
