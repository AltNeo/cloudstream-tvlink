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

    private class CountingPersistence(
        private val delegate: InMemoryProgressPersistence = InMemoryProgressPersistence(),
    ) : ProgressPersistence by delegate {
        private val mainThread: Thread = Thread.currentThread()
        @Volatile var saves = 0
        override fun save(profileKey: String, value: PersistedProgress) {
            if (Thread.currentThread() === mainThread) throw IllegalStateException("persistence on the main thread")
            saves++
            delegate.save(profileKey, value)
        }
    }

    private class QueueLink {
        private data class Item(val target: ProgressSyncTvHook, val peer: String, val token: String, val gen: Long, val payload: Any?)
        private val queue = ArrayDeque<Item>()
        var dropEntryPages = false
        @Volatile var failAll = false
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
                noMain(); if (failAll) return false; sentClocks++
                add(Item(target(), sourcePeer, token, generation, clock))
                return true
            }
            override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: ProgressSummaryPage): Boolean {
                noMain(); if (failAll) return false; sentSummaryPages++
                add(Item(target(), sourcePeer, token, generation, page))
                return true
            }
            override fun sendRequestPage(peerId: String, token: String, generation: Long, page: ProgressRequestPage): Boolean {
                if (failAll) return false
                add(Item(target(), sourcePeer, token, generation, page))
                return true
            }
            override fun sendEntryPage(peerId: String, token: String, generation: Long, page: ProgressEntryPage): Boolean {
                noMain(); if (failAll) return false; sentEntryPages++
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
        val persistA = CountingPersistence()
        val persistB = CountingPersistence()
        val link = QueueLink()
        val actorA = ManualExec("actor-a"); val laneA = ManualExec("lane-a")
        val actorB = ManualExec("actor-b"); val laneB = ManualExec("lane-b")
        init {
            link.execs = listOf(actorA, laneA, actorB, laneB)
            link.mainThread = Thread.currentThread()
        }
        val homeRefreshesA = java.util.concurrent.atomic.AtomicInteger()
        val homeRefreshesB = java.util.concurrent.atomic.AtomicInteger()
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
                refreshHome = { homeRefreshesA.incrementAndGet() },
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
                refreshHome = { homeRefreshesB.incrementAndGet() },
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
        // Fix pass 4 (rule A/D): the phone has the extension and the parent slot is free, so the title is
        // imported under the sender's ids on either device.
        assertEquals("free slot is imported on a phone with the extension", -1001, rig.portB.resumes[-202]?.episodeId)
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
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 15_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 15_000L, false)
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
        // Rule A/D: with the extension and a free slot a phone imports too ...
        assertEquals(-1001, rig.portB.resumes[-202]?.episodeId)
        assertEquals(50_000L, rig.portB.positions[-1001]?.positionMs)
        // ... but without the extension it still skips (ruling 6) and writes nothing.
        val noExt = Rig(bIsTv = false, bExtensions = mutableSetOf())
        noExt.portA.seed()
        noExt.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        noExt.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        noExt.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        noExt.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        noExt.connect()
        assertNull("phone without the extension skips", noExt.managerBRef.currentState()?.cards?.values?.firstOrNull { !it.finishedRemoved })
        assertTrue(noExt.portB.resumes.isEmpty())
        assertTrue(noExt.portB.positions.isEmpty())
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
        rig2.managerBRef.onLocalAllResumeRemovedForTest(5_000L)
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


    // ================= actor / data-safety tests (batch 3 fix pass 2) =================

    private fun wirePos(
        parent: Int, episodeId: Int, ep: Int, positionMs: Long, timeMs: Long,
        url: String = "https://media.example/show?opaque=1",
    ) = com.lagradost.cloudstream3.lanlink.wire.ProgressPositionWire(
        apiName = "P", url = url, dubKey = null, parentId = parent, episodeId = episodeId,
        episode = ep, season = 1, positionMs = positionMs, durationMs = 300_000L, timeMs = timeMs, dated = true,
    )

    @Test
    fun hook_storm_is_coalesced_and_persisted_and_sent_only_after_the_debounce() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.connect()
        val savesBefore = rig.persistA.saves
        val summariesBefore = rig.link.sentSummaryPages
        for (i in 1..300) rig.managerARef.onLocalPosWriteForTest(-1001, i * 1_000L, 600_000L, 2_000L + i)
        rig.actorA.drain(advanceMs = 0L)
        rig.laneA.drain()
        assertEquals("no disk write per tick", savesBefore, rig.persistA.saves)
        assertEquals("no summary per tick", summariesBefore, rig.link.sentSummaryPages)
        assertTrue("one debounce timer pending", rig.actorA.pendingTimers() >= 1)
        assertEquals("state already holds the newest tick", 300_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        rig.actorA.drain(advanceMs = 2_000L)
        rig.laneA.drain()
        assertEquals("one flush writes once", savesBefore + 1, rig.persistA.saves)
        assertTrue("one summary after the debounce", rig.link.sentSummaryPages > summariesBefore)
    }

    @Test
    fun hooks_do_nothing_until_a_peer_is_approved_and_a_throwing_listener_never_escapes() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val throwing = object : ProgressHookListener {
            override fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long, accountKey: String?) { calls.incrementAndGet(); error("boom") }
            override fun onLocalResumeWrite(parentId: Int, episodeId: Int?, episode: Int?, season: Int?, updateTime: Long?, nowMs: Long, accountKey: String?) { calls.incrementAndGet(); error("boom") }
            override fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long, accountKey: String?) { calls.incrementAndGet(); error("boom") }
            override fun onLocalAllResumeRemoved(nowMs: Long, accountKey: String?) { calls.incrementAndGet(); error("boom") }
        }
        try {
            TvLinkProgressHooks.clear()
            TvLinkProgressHooks.install(throwing)
            TvLinkProgressHooks.onLocalPosWrite(1, 1L, 60_000L)
            TvLinkProgressHooks.onLocalResumeWrite(1, 1, 1, 1, null)
            assertEquals("never paired: nothing is called", 0, calls.get())
            TvLinkProgressHooks.active = true
            TvLinkProgressHooks.onLocalPosWrite(1, 1L, 60_000L)
            TvLinkProgressHooks.onLocalResumeWrite(1, 1, 1, 1, null)
            TvLinkProgressHooks.onLocalResumeRemoved(1)
            TvLinkProgressHooks.onLocalAllResumeRemoved()
            assertEquals("listener ran, its failure was swallowed", 4, calls.get())
        } finally {
            TvLinkProgressHooks.clear()
        }
    }

    @Test
    fun a_failed_summary_send_is_not_activation_and_is_retried_by_the_next_trigger_and_once_after_5s() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerA = rig.managerARef; rig.managerB = rig.managerBRef
        rig.link.failAll = true
        rig.managerARef.onProgressSessionOpened("peer", "tok", 1L)
        rig.actorA.drain(); rig.laneA.drain(); rig.actorA.drain()
        assertEquals(0, rig.link.sentSummaryPages)
        rig.link.failAll = false
        rig.actorA.drain(advanceMs = 5_000L) // the single 5 s retry
        rig.laneA.drain()
        assertTrue("retried after 5 s", rig.link.sentSummaryPages > 0)
        // Trigger path: a later local save re-activates when nothing else did.
        val rig2 = Rig()
        rig2.portA.seed()
        rig2.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig2.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig2.managerA = rig2.managerARef; rig2.managerB = rig2.managerBRef
        rig2.link.failAll = true
        rig2.managerARef.onProgressSessionOpened("peer", "tok", 1L)
        rig2.actorA.drain(); rig2.laneA.drain(); rig2.actorA.drain()
        rig2.link.failAll = false
        rig2.managerARef.onLocalPosWriteForTest(-1001, 40_000L, 300_000L, 3_000L)
        rig2.actorA.drain(advanceMs = 2_000L); rig2.laneA.drain()
        assertTrue("next trigger resends", rig2.link.sentSummaryPages > 0)
    }

    @Test
    fun auto_advance_keeps_the_new_episode_protected_while_remote_entries_arrive() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 900L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 900L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1002, 2, 1, 900L)
        rig.connect()
        // A's player attaches with an unknown id (0), saves ep1, then auto-advances to ep2.
        rig.managerARef.onPlayerActive(0)
        rig.managerARef.onLocalPosWriteForTest(-1001, 280_000L, 300_000L, 2_000L)
        rig.portA.positions[-1001] = ProgressStoredPosition(280_000L, 300_000L)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1002, 2, 1, 5_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1002, 2, 1, 5_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1002, 10_000L, 300_000L, 5_100L)
        rig.portA.positions[-1002] = ProgressStoredPosition(10_000L, 300_000L)
        rig.link.pump()
        // B watched ep2 later and further: it must not touch A's upstream while A plays ep2.
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1002, 2, 1, 9_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1002, 2, 1, 9_000L, false)
        rig.managerBRef.onLocalPosWriteForTest(-1002, 55_000L, 300_000L, 9_100L)
        rig.portB.positions[-1002] = ProgressStoredPosition(55_000L, 300_000L)
        rig.link.pump()
        assertEquals("playing ep2 untouched", 10_000L, rig.portA.positions[-1002]?.positionMs)
        assertEquals("card untouched while playing", 5_000L, rig.portA.resumes[-202]?.updateTime)
        rig.managerARef.onPlayerClosed()
        rig.link.pump()
        assertEquals("compared again after the player closed", 55_000L, rig.portA.positions[-1002]?.positionMs)
        assertEquals(9_000L, rig.portA.resumes[-202]?.updateTime)
    }

    @Test
    fun an_apply_never_overwrites_a_local_save_whose_hook_is_still_queued() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 20_000L, 300_000L, 1_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(20_000L, 300_000L)
        rig.connect()
        // The apply is already queued on A's actor when the player's save lands upstream (hook still to come).
        val entry = com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage(
            "race", 0, false, positions = listOf(wirePos(-202, -1001, 2, 60_000L, 5_000L)),
        )
        rig.managerARef.onProgressPayload("peer", "tok", 1L, entry)
        rig.portA.positions[-1001] = ProgressStoredPosition(90_000L, 300_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 90_000L, 300_000L, 9_000L)
        rig.link.pump()
        assertEquals("the player's newer save survives", 90_000L, rig.portA.positions[-1001]?.positionMs)
        assertEquals(90_000L, rig.managerARef.currentState()?.positions?.values?.single()?.positionMs)
        assertEquals("peer converges to it", 90_000L, rig.managerBRef.currentState()?.positions?.values?.single()?.positionMs)
    }

    @Test
    fun a_merge_announcing_more_than_20_changes_backs_up_real_upstream_values_and_restore_returns_them() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        for (i in 0 until 25) {
            rig.portA.seed(parentId = 1000 + i, url = "https://media.example/show$i")
            rig.managerARef.onLocalResumeWriteForTest(1000 + i, 2000 + i, 1, 1, 10_000L + i)
            rig.portA.resumes[1000 + i] = ProgressStoredResume(1000 + i, 2000 + i, 1, 1, 10_000L + i, false)
        }
        // B already owns one unrelated card and a position that sync must be able to give back.
        rig.portB.seed(parentId = 7000, url = "https://media.example/own")
        rig.portB.resumes[7000] = ProgressStoredResume(7000, 7100, 1, 1, 500L, false)
        rig.portB.positions[7100] = ProgressStoredPosition(33_000L, 300_000L)
        rig.connect()
        assertTrue("B imported A's cards", rig.portB.resumes.size > 1)
        assertTrue(rig.logs.any { it.startsWith("B:") && it.contains("reason=merge") })
        assertTrue("restore succeeds", rig.managerBRef.restoreLatestBackup())
        assertEquals("exactly the pre-merge upstream", setOf(7000), rig.portB.resumes.keys)
        assertEquals(33_000L, rig.portB.positions[7100]?.positionMs)
    }

    @Test
    fun an_imported_card_gives_way_to_the_local_ids_when_the_tv_plays_it_itself() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.connect()
        assertNotNull("imported under the phone's ids", rig.portB.resumes[-202])
        // The TV's own extension builds different ids for the very same episode.
        rig.portB.seed(parentId = -303)
        rig.managerBRef.onLocalResumeWriteForTest(-303, -5001, 2, 1, 9_000L)
        rig.portB.resumes[-303] = ProgressStoredResume(-303, -5001, 2, 1, 9_000L, false)
        rig.managerBRef.onLocalPosWriteForTest(-5001, 70_000L, 300_000L, 9_100L)
        rig.portB.positions[-5001] = ProgressStoredPosition(70_000L, 300_000L)
        rig.link.pump()
        assertNull("duplicate imported card is gone", rig.portB.resumes[-202])
        assertEquals("phone gets the TV's viewing", 70_000L, rig.portA.positions[-1001]?.positionMs)
        rig.managerBRef.onLocalPosWriteForTest(-5001, 85_000L, 300_000L, 12_000L)
        rig.portB.positions[-5001] = ProgressStoredPosition(85_000L, 300_000L)
        rig.link.pump()
        assertEquals("later TV progress keeps syncing", 85_000L, rig.portA.positions[-1001]?.positionMs)
    }

    @Test
    fun a_small_upstream_drift_is_reconciled_per_key_and_a_dated_position_stays_dated() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.connect()
        rig.link.pump()
        val backupsBefore = rig.persistA.backupCount("profile")
        // CloudStream's own backup restore swaps upstream data without any hook.
        rig.portA.resumes.clear()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 100L, false)
        rig.portA.positions[-1001] = ProgressStoredPosition(250_000L, 300_000L)
        val restarted = TvLinkProgressSyncManager(
            port = rig.portA, persistence = rig.persistA,
            transport = rig.link.transportFor({ rig.managerBRef }),
            authorizePeer = { _, _ -> true }, clock = { rig.now },
            actor = ManualExec("restart-actor"), lane = ManualExec("restart-lane"),
        )
        val state = restarted.currentState()!!
        // A dated record stays dated with its own time (upstream was written after that save).
        assertEquals(250_000L, state.positions.values.single().positionMs)
        assertTrue("dated record stays dated", state.positions.values.single().dated)
        assertEquals(2_100L, state.positions.values.single().timeMs)
        assertEquals("small drift is reconciled per key, nothing wiped", backupsBefore, rig.persistA.backupCount("profile"))
    }

    @Test
    fun home_is_refreshed_once_after_an_apply_batch_and_never_while_a_player_is_open() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 900L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 900L, false)
        rig.connect()
        assertEquals("nothing applied that needed a reload yet or at most one", true, rig.homeRefreshesA.get() <= 1)
        val base = rig.homeRefreshesA.get()
        // Player open on A: a remote change applies to another title's data but home must wait.
        rig.managerARef.onPlayerActive(null)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1003, 3, 1, 5_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1003, 3, 1, 5_000L, false)
        rig.managerBRef.onLocalPosWriteForTest(-1003, 70_000L, 300_000L, 5_100L)
        rig.portB.positions[-1003] = ProgressStoredPosition(70_000L, 300_000L)
        rig.link.pump()
        assertEquals("no reload while the player is open", base, rig.homeRefreshesA.get())
        rig.managerARef.onPlayerClosed()
        rig.link.pump()
        assertEquals("exactly one reload after it closed", base + 1, rig.homeRefreshesA.get())
    }

    @Test
    fun hand_removal_tombstones_survive_a_fingerprint_rebuild_unless_the_restored_data_holds_the_card() {
        val rig = Rig()
        rig.portA.seed(); rig.portA.seed(parentId = -303, url = "https://media.example/other")
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.portA.resumes[-303] = ProgressStoredResume(-303, -3001, 1, 1, 2_100L, false)
        rig.managerARef.currentState() // state built from upstream
        rig.portA.resumes.remove(-202)
        rig.managerARef.onLocalResumeRemovedForTest(-202, finishedByPlayer = false, nowMs = 5_000L)
        rig.link.pump()
        val removedKey = progressCardKey("P", "https://media.example/show?opaque=1")
        assertTrue(rig.managerARef.currentState()!!.manualRemoved.containsKey(removedKey))
        // A CloudStream backup restore changes upstream behind our back (a different card set).
        rig.portA.resumes[-303] = ProgressStoredResume(-303, -3001, 3, 1, 9_000L, false)
        fun restart() = TvLinkProgressSyncManager(
            port = rig.portA, persistence = rig.persistA, transport = rig.link.transportFor({ rig.managerBRef }),
            authorizePeer = { _, _ -> true }, clock = { rig.now },
            actor = ManualExec("r-actor"), lane = ManualExec("r-lane"),
        )
        val rebuilt = restart().currentState()!!
        assertTrue("tombstone kept across the rebuild", rebuilt.manualRemoved.containsKey(removedKey))
        // If the restored data itself contains the card, the tombstone no longer applies.
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 9_500L, false)
        val withCard = restart().currentState()!!
        assertTrue(!withCard.manualRemoved.containsKey(removedKey))
        assertNotNull(withCard.cards[removedKey])
    }

    // ================= fix pass 3 =================

    private fun restart(rig: Rig, tag: String = "r") = TvLinkProgressSyncManager(
        port = rig.portA, persistence = rig.persistA, transport = rig.link.transportFor({ rig.managerBRef }),
        authorizePeer = { _, _ -> true }, clock = { rig.now },
        actor = ManualExec("$tag-actor"), lane = ManualExec("$tag-lane"),
    )

    private fun cardWire(parent: Int, episodeId: Int, ep: Int, timeMs: Long, finished: Boolean = false) =
        com.lagradost.cloudstream3.lanlink.wire.ProgressCardWire(
            apiName = "P", url = "https://media.example/show?opaque=1", dubKey = null, parentId = parent,
            episodeId = if (finished) null else episodeId, episode = if (finished) null else ep,
            season = if (finished) null else 1, timeMs = timeMs, finishedRemoved = finished,
            meta = com.lagradost.cloudstream3.lanlink.wire.ProgressCardMetaWire(
                com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries, "Placeholder Show", null, 100L,
            ),
        )

    @Test
    fun b1_a_kill_inside_the_debounce_keeps_every_date_and_takes_the_upstream_value() {
        val rig = Rig()
        rig.portA.seed()
        rig.portA.seed(parentId = -303, url = "https://media.example/other")
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.managerARef.onLocalResumeWriteForTest(-303, -3001, 1, 1, 1_100L)
        rig.portA.resumes[-303] = ProgressStoredResume(-303, -3001, 1, 1, 1_100L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 20_000L, 300_000L, 1_200L)
        rig.managerARef.onLocalPosWriteForTest(-3001, 44_000L, 300_000L, 1_300L)
        rig.portA.positions[-1001] = ProgressStoredPosition(20_000L, 300_000L)
        rig.portA.positions[-3001] = ProgressStoredPosition(44_000L, 300_000L)
        rig.connect(); rig.link.pump() // everything persisted with dates
        // The user keeps watching; upstream moves on every tick but the 2 s debounce has not written yet.
        rig.portA.positions[-1001] = ProgressStoredPosition(90_000L, 300_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 5_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 90_000L, 300_000L, 5_000L)
        rig.actorA.drain(advanceMs = 0L) // state moved in memory, disk not yet: process dies here
        val reborn = restart(rig)
        val state = reborn.currentState()!!
        val other = state.positions.values.single { it.positionMs == 44_000L }
        assertTrue("an untouched key keeps its date", other.dated && other.timeMs == 1_300L)
        val moved = state.positions.values.single { it.positionMs == 90_000L }
        assertTrue("a dated record stays dated at the saved time", moved.dated && moved.timeMs == 1_200L)
        assertEquals("nothing wiped, no rebuild backup", 0, rig.persistA.backupCount("profile") - 0)
    }

    @Test
    fun b3_the_late_evening_rewatch_survives_a_swipe_away_and_beats_the_older_farther_place() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        // 19:00: the other device watched to 35:00.
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 3, 1, 1_000L, false)
        rig.portB.positions[-1001] = ProgressStoredPosition(2_100_000L, 3_000_000L)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 3, 1, 1_000L)
        rig.managerBRef.onLocalPosWriteForTest(-1001, 2_100_000L, 3_000_000L, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 3, 1, 500L, false)
        rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 3_000_000L)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 3, 1, 500L)
        rig.connect()
        rig.link.pump()
        rig.managerARef.onProgressSessionClosed("peer", "tok", 1L)
        rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
        // 22:00: restarted ep3 on this device, saved (dated) at 12:00, kept watching to 12:30, then
        // Home + swipe away inside the debounce window with the player still open.
        rig.now = 10_000L
        rig.portA.positions[-1001] = ProgressStoredPosition(720_000L, 3_000_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 720_000L, 3_000_000L, 10_000L)
        rig.actorA.drain(advanceMs = 3_000L) // persisted with its date
        rig.portA.positions[-1001] = ProgressStoredPosition(722_000L, 3_000_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 722_000L, 3_000_000L, 10_500L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 3, 1, 10_500L, false) // upstream stamps every tick
        rig.actorA.drain(advanceMs = 0L)
        // Process dies: both sides restart from disk and meet again.
        val link2 = QueueLink()
        link2.mainThread = Thread.currentThread()
        var a2: TvLinkProgressSyncManager? = null
        var b2: TvLinkProgressSyncManager? = null
        val exA = ManualExec("a2"); val laA = ManualExec("a2l"); val exB = ManualExec("b2"); val laB = ManualExec("b2l")
        link2.execs = listOf(exA, laA, exB, laB)
        a2 = TvLinkProgressSyncManager(
            port = rig.portA, persistence = rig.persistA, transport = link2.transportFor({ b2!! }),
            authorizePeer = { _, _ -> true }, clock = { rig.now }, actor = exA, lane = laA,
        )
        b2 = TvLinkProgressSyncManager(
            port = rig.portB, persistence = rig.persistB, transport = link2.transportFor({ a2 }),
            authorizePeer = { _, _ -> true }, clock = { rig.now }, actor = exB, lane = laB,
        )
        a2.onProgressSessionOpened("peer", "tok2", 2L)
        b2.onProgressSessionOpened("peer", "tok2", 2L)
        link2.pump()
        assertEquals("the later viewing is not replaced by the older, farther place", 722_000L, rig.portA.positions[-1001]?.positionMs)
        val onOther = rig.portB.positions[-1001]?.positionMs ?: -1L
        assertTrue("the other device receives it (within 3 s of position, was $onOther)", kotlin.math.abs(onOther - 722_000L) <= 3_000L)
    }

    @Test
    fun a_finish_whose_hook_was_lost_in_a_kill_leaves_a_local_tombstone_not_a_silent_drop() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.connect(); rig.link.pump()
        val key = rig.managerARef.currentState()!!.cards.keys.single()
        // The player removed the card (finish) but the process died before the hook ran.
        rig.portA.resumes.remove(-202)
        val reborn = restart(rig)
        val state = reborn.currentState()!!
        assertTrue("card left a trace", state.manualRemoved.containsKey(key) || state.cards[key]?.finishedRemoved == true)
    }

    @Test
    fun while_playing_the_state_is_saved_about_every_five_seconds_and_at_once_on_close() {
        val rig = Rig()
        rig.portA.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.connect(); rig.link.pump()
        rig.managerARef.onPlayerActive(-1001)
        rig.actorA.drain(advanceMs = 3_000L)
        val before = rig.persistA.saves
        for (sec in 1..10) { // one tick per second for 10 s
            rig.now += 1_000L
            rig.portA.positions[-1001] = ProgressStoredPosition(sec * 1_000L + 20_000L, 300_000L)
            rig.managerARef.onLocalPosWriteForTest(-1001, sec * 1_000L + 20_000L, 300_000L, rig.now)
            rig.actorA.drain(advanceMs = 1_000L)
        }
        val during = rig.persistA.saves - before
        assertTrue("saves while playing are throttled (was $during over 10 s)", during in 1..3)
        val beforeClose = rig.persistA.saves
        rig.managerARef.onLocalPosWriteForTest(-1001, 40_000L, 300_000L, rig.now + 10)
        rig.managerARef.onPlayerClosed()
        rig.actorA.drain(advanceMs = 0L)
        assertTrue("closing saves at once", rig.persistA.saves > beforeClose)
    }

    @Test
    fun after_a_cloudstream_restore_even_a_small_one_values_stay_undated() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 50_000L, 300_000L, 2_100L)
        rig.portA.positions[-1001] = ProgressStoredPosition(50_000L, 300_000L)
        rig.connect(); rig.link.pump()
        rig.portA.positions[-1001] = ProgressStoredPosition(10_000L, 300_000L) // restored, older
        rig.managerARef.onUpstreamRestored()
        rig.actorA.drain(advanceMs = 0L)
        val rec = rig.managerARef.currentState()!!.positions.values.single()
        assertEquals(10_000L, rec.positionMs)
        assertFalse("a restored value never inherits the newer date", rec.dated)
    }

    @Test
    fun a_new_episode_of_an_already_imported_card_reaches_the_tv_store_in_any_order() {
        // QA 2b: the TV lacks the extension, imported the title earlier (S1E3), then the phone plays S1E1.
        for (order in 0 until 4) {
            val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
            rig.portA.seed()
            rig.portA.resumes[-202] = ProgressStoredResume(-202, -1003, 3, 1, 2_000L, false)
            rig.portA.positions[-1003] = ProgressStoredPosition(26_000L, 300_000L)
            rig.managerARef.onLocalResumeWriteForTest(-202, -1003, 3, 1, 2_000L)
            rig.managerARef.onLocalPosWriteForTest(-1003, 26_000L, 300_000L, 2_100L)
            rig.connect(); rig.link.pump()
            assertEquals("imported S1E3 first (order $order)", -1003, rig.portB.resumes[-202]?.episodeId)
            if (order >= 2) { rig.managerARef.onProgressSessionClosed("peer", "tok", 1L); rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L) }
            rig.now = 50_000L
            rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 50_000L, false)
            rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 300_000L)
            if (order % 2 == 0) { // card first
                rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 50_000L)
                rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 300_000L, 50_100L)
            } else { // position first
                rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 300_000L, 50_100L)
                rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 50_000L)
            }
            if (order >= 2) {
                rig.managerARef.onProgressSessionOpened("peer", "tok2", 2L)
                rig.managerBRef.onProgressSessionOpened("peer", "tok2", 2L)
            }
            rig.link.pump()
            assertEquals("card of the new episode is in the TV store (order $order)", -1001, rig.portB.resumes[-202]?.episodeId)
            assertEquals("position of the new episode is in the TV store (order $order)", 60_000L, rig.portB.positions[-1001]?.positionMs)
        }
    }

    @Test
    fun a_later_phone_replay_wins_over_an_unmapped_finished_position_of_the_same_card_on_the_tv() {
        // QA 2a: the TV store holds S1E2 at 150/150 s under the very id the phone uses, but the sync state
        // never mapped it. The phone replays to 60 s later: the latest viewing must win.
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        rig.portA.seed(); rig.portB.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1002, 2, 1, 1_000L, false)
        rig.portA.positions[-1002] = ProgressStoredPosition(150_000L, 150_000L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1003, 3, 1, 900L, false) // the TV's own S1E3 card
        rig.portB.positions[-1002] = ProgressStoredPosition(150_000L, 150_000L) // unmapped S1E2
        rig.managerARef.onLocalResumeWriteForTest(-202, -1002, 2, 1, 1_000L)
        rig.managerARef.onLocalPosWriteForTest(-1002, 150_000L, 150_000L, 1_100L)
        rig.connect(); rig.link.pump()
        rig.now = 60_000L
        rig.portA.positions[-1002] = ProgressStoredPosition(60_000L, 150_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1002, 2, 1, 60_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1002, 60_000L, 150_000L, 60_100L)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1002, 2, 1, 60_000L)
        rig.link.pump()
        assertEquals("the later replay reaches the TV store", 60_000L, rig.portB.positions[-1002]?.positionMs)
    }

    @Test
    fun id_rule_matrix_header_x_position_x_device_x_arrival_order() {
        for (tv in listOf(true, false)) for (header in 0..2) for (pos in 0..2) for (cardFirst in listOf(true, false)) {
            val tag = "tv=$tv header=$header pos=$pos cardFirst=$cardFirst"
            val rig = if (tv) Rig(bIsTv = true, bExtensions = mutableSetOf()) else Rig(bIsTv = false)
            rig.portA.seed()
            // header: 0 none, 1 matching (a handoff / title page wrote it), 2 foreign (another title owns the id)
            if (header == 1) rig.portB.seed()
            if (header == 2) rig.portB.seed(url = "https://media.example/other")
            // position: 0 none, 1 an unmapped stored position, 2 mapped to another episode of another title
            if (pos == 1) rig.portB.positions[-1001] = ProgressStoredPosition(120_000L, 150_000L)
            if (pos == 2) {
                rig.portB.seed(parentId = -303, api = "Q", url = "https://media.example/third") // the phone A has no extension Q: it never imports this
                rig.portB.resumes[-303] = ProgressStoredResume(-303, -1001, 1, 1, 100L, false)
                rig.portB.positions[-1001] = ProgressStoredPosition(40_000L, 150_000L)
                rig.managerBRef.onLocalResumeWriteForTest(-303, -1001, 1, 1, 100L)
            }
            rig.connect(); rig.link.pump()
            val posBefore = rig.portB.positions[-1001]?.positionMs
            rig.now = 50_000L
            rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 50_000L, false)
            rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 150_000L)
            if (cardFirst) {
                rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 50_000L)
                rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 150_000L, 50_100L)
            } else {
                rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 150_000L, 50_100L)
                rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 50_000L)
            }
            rig.link.pump()
            val shouldWrite = header != 2 && pos != 2
            if (shouldWrite) {
                assertEquals("card reaches the real store ($tag)", -1001, rig.portB.resumes[-202]?.episodeId)
                // An unmapped stored position is merged as UNDATED: ruling 3 keeps a farther undated place.
                assertEquals("position in the real store ($tag)", if (pos == 1) 120_000L else 60_000L, rig.portB.positions[-1001]?.positionMs)
                assertNotNull("header exists next to it ($tag)", rig.portB.headers[-202])
            } else {
                assertNull("no foreign write of the card ($tag)", rig.portB.resumes[-202])
                assertEquals("no foreign write of the position ($tag) raw=${rig.managerBRef.currentPersisted()?.rawEpisodes} eps=${rig.managerBRef.currentPersisted()?.episodeInfos?.keys?.map { it.takeLast(12) }}", posBefore, rig.portB.positions[-1001]?.positionMs)
                if (header == 2) assertEquals("foreign header untouched ($tag)", "https://media.example/other", rig.portB.headers[-202]?.url)
            }
        }
    }

    @Test
    fun a_state_entry_that_never_reached_the_store_is_healed_on_the_next_session_open_but_a_tombstone_is_not() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        rig.portA.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 150_000L)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 150_000L, 1_100L)
        rig.connect(); rig.link.pump()
        assertEquals(-1001, rig.portB.resumes[-202]?.episodeId)
        // Simulate what an older build left behind: the store lost the entry although the state has it.
        rig.portB.resumes.clear(); rig.portB.positions.clear()
        rig.actorB.drain(advanceMs = 3_000L)
        val before = rig.homeRefreshesB.get()
        rig.managerARef.onProgressSessionClosed("peer", "tok", 1L); rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
        rig.managerARef.onProgressSessionOpened("peer", "tok2", 2L); rig.managerBRef.onProgressSessionOpened("peer", "tok2", 2L)
        rig.link.pump()
        assertEquals("card healed", -1001, rig.portB.resumes[-202]?.episodeId)
        assertEquals("position healed", 60_000L, rig.portB.positions[-1001]?.positionMs)
        rig.actorB.drain(advanceMs = 3_000L)
        assertEquals("Home refreshes once after a heal that wrote", before + 1, rig.homeRefreshesB.get())
        // A second open with nothing left to heal does not refresh again.
        rig.managerBRef.onProgressSessionClosed("peer", "tok2", 2L)
        rig.managerBRef.onProgressSessionOpened("peer", "tok3", 3L)
        rig.link.pump(); rig.actorB.drain(advanceMs = 3_000L)
        assertEquals("no refresh when nothing was healed", before + 1, rig.homeRefreshesB.get())
    }

    private val opaqueShapes = listOf(
        """{"id":61617,"type":"tv"}""",
        """{"id":61617,"name":"Ünï cödé / a b","path":"x/y//z/"}""",
        """{"id":1,"pad":"${"x".repeat(3_000)}"}""",
        "/title/123",
        "61617",
    )

    private fun playOnSource(rig: Rig, source: FakePort, mgr: TvLinkProgressSyncManager, parent: Int, ep: Int, url: String) {
        source.seed(parentId = parent, url = url)
        source.resumes[parent] = ProgressStoredResume(parent, ep, 1, 1, 1_000L, false)
        source.positions[ep] = ProgressStoredPosition(60_000L, 150_000L)
        mgr.onLocalResumeWriteForTest(parent, ep, 1, 1, 1_000L)
        mgr.onLocalPosWriteForTest(ep, 60_000L, 150_000L, 1_100L)
    }

    @Test
    fun opaque_title_urls_sync_both_directions_byte_for_byte() {
        for (url in opaqueShapes) for (phoneToTv in listOf(true, false)) {
            val rig = Rig(aIsTv = !phoneToTv, bIsTv = phoneToTv)
            val (src, dst, mgr) = if (phoneToTv) Triple(rig.portA, rig.portB, rig.managerARef) else Triple(rig.portB, rig.portA, rig.managerBRef)
            playOnSource(rig, src, mgr, -202, -1001, url)
            rig.connect(); rig.link.pump()
            val tag = "${url.take(12)} phoneToTv=$phoneToTv"
            assertEquals("header url ($tag)", url, dst.headers[-202]?.url)
            assertEquals("resume ($tag)", -1001, dst.resumes[-202]?.episodeId)
            assertEquals("position ($tag)", 60_000L, dst.positions[-1001]?.positionMs)
            assertTrue("no url in logs ($tag)", rig.logs.none { it.contains(url.take(10)) })
        }
    }

    @Test
    fun opaque_urls_are_compared_byte_for_byte_while_http_trailing_slashes_are_still_trimmed() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        playOnSource(rig, rig.portA, rig.managerARef, -202, -1001, "Id/")
        playOnSource(rig, rig.portA, rig.managerARef, -203, -1002, "id")
        playOnSource(rig, rig.portA, rig.managerARef, -204, -1003, "a  b")
        playOnSource(rig, rig.portA, rig.managerARef, -205, -1004, "https://media.example/x/")
        rig.connect(); rig.link.pump()
        assertEquals(4, rig.managerARef.currentState()?.cards?.size)
        assertEquals(setOf("Id/", "id", "a  b", "https://media.example/x"), rig.portB.headers.values.map { it.url }.toSet())
    }

    @Test
    fun a_url_too_long_to_page_is_skipped_alone_and_the_other_entries_still_sync() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        val huge = "\"".repeat(8_000) // legal size, but escapes to more than the page budget
        playOnSource(rig, rig.portA, rig.managerARef, -202, -1001, huge)
        playOnSource(rig, rig.portA, rig.managerARef, -203, -1002, """{"id":2}""")
        rig.connect(); rig.link.pump()
        assertNull(rig.portB.resumes[-202])
        assertEquals(-1002, rig.portB.resumes[-203]?.episodeId)
        assertEquals(60_000L, rig.portB.positions[-1002]?.positionMs)
    }

    @Test
    fun a_position_pending_for_an_unrecognised_header_is_mapped_and_synced_once_the_header_is_known() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        // An older build kept the position pending: the resume exists but no header could be read.
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 150_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 150_000L, 1_100L)
        rig.connect(); rig.link.pump()
        assertEquals(0, rig.managerARef.currentState()?.cards?.size ?: 0)
        assertNull(rig.portB.resumes[-202])
        rig.actorA.drain(advanceMs = 3_000L)
        // The header becomes recognisable (opaque url); the next load or session open maps it, no new viewing.
        rig.portA.seed(url = """{"id":61617,"type":"tv"}""")
        rig.managerARef.onProgressSessionClosed("peer", "tok", 1L); rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
        rig.managerARef.onProgressSessionOpened("peer", "tok2", 2L); rig.managerBRef.onProgressSessionOpened("peer", "tok2", 2L)
        rig.link.pump()
        assertEquals(1, rig.managerARef.currentState()?.cards?.size)
        assertEquals("""{"id":61617,"type":"tv"}""", rig.portB.headers[-202]?.url)
        assertEquals(60_000L, rig.portB.positions[-1001]?.positionMs)
    }

    @Test
    fun idle_devices_exchange_a_summary_and_then_nothing_across_200_reconnects_with_clock_error() {
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        playOnSource(rig, rig.portA, rig.managerARef, -202, -1001, """{"id":1}""")
        playOnSource(rig, rig.portA, rig.managerARef, -203, -1002, "https://media.example/b")
        rig.connect(); rig.link.pump()
        rig.managerARef.onProgressSessionClosed("peer", "tok", 1L); rig.managerBRef.onProgressSessionClosed("peer", "tok", 1L)
        rig.link.pump()
        val stateA = rig.managerARef.currentState()
        val stateB = rig.managerBRef.currentState()
        val resumesA = HashMap(rig.portA.resumes); val resumesB = HashMap(rig.portB.resumes)
        val backupsA = rig.persistA.backupCount("profile"); val backupsB = rig.persistB.backupCount("profile")
        val pagesBefore = rig.link.sentEntryPages
        val rng = java.util.Random(7)
        for (i in 0 until 200) {
            rig.aSkew = (rng.nextInt(1_001) - 500).toLong(); rig.bSkew = (rng.nextInt(1_001) - 500).toLong()
            rig.now += 60_000L
            rig.managerARef.onProgressSessionOpened("peer", "t$i", 10L + i); rig.managerBRef.onProgressSessionOpened("peer", "t$i", 10L + i)
            rig.link.pump()
            rig.managerARef.onProgressSessionClosed("peer", "t$i", 10L + i); rig.managerBRef.onProgressSessionClosed("peer", "t$i", 10L + i)
            rig.link.pump()
        }
        assertEquals("no entry pages", pagesBefore, rig.link.sentEntryPages)
        assertEquals(stateA, rig.managerARef.currentState()); assertEquals(stateB, rig.managerBRef.currentState())
        assertEquals(resumesA, rig.portA.resumes); assertEquals(resumesB, rig.portB.resumes)
        assertEquals(backupsA, rig.persistA.backupCount("profile")); assertEquals(backupsB, rig.persistB.backupCount("profile"))
    }

    @Test
    fun a_state_card_that_never_reached_the_store_is_not_mistaken_for_a_hand_removal() {
        // QA 2b: the old build left the card in the sync state only; the next reconcile saw "no resume" and
        // wrote a hand-removal tombstone, which then blocked the card for good.
        val rig = Rig(bIsTv = true, bExtensions = mutableSetOf())
        rig.portA.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.portA.positions[-1001] = ProgressStoredPosition(60_000L, 150_000L)
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L)
        rig.managerARef.onLocalPosWriteForTest(-1001, 60_000L, 150_000L, 1_100L)
        rig.connect(); rig.link.pump()
        rig.actorB.drain(advanceMs = 3_000L)
        // Craft what the old build persisted: ids never resolved, nothing in the store, stale fingerprint.
        val saved = rig.persistB.load("profile")!!
        val cardKey = saved.state.cards.keys.single()
        val epKey = saved.state.cards.values.single().episodeKey!!
        val crafted = saved.copy(
            cardInfos = saved.cardInfos + (cardKey to saved.cardInfos[cardKey]!!.copy(localParentKnown = false)),
            episodeInfos = saved.episodeInfos + (epKey to saved.episodeInfos[epKey]!!.copy(episodeId = null)),
            rawParents = emptyMap(), rawEpisodes = emptyMap(), fingerprint = "stale",
        )
        Thread { rig.persistB.save("profile", crafted) }.also { it.start() }.join() // persistence is off-main only
        rig.portB.resumes.clear(); rig.portB.positions.clear()
        val reborn = restart(rig, "reb").let {
            TvLinkProgressSyncManager(
                port = rig.portB, persistence = rig.persistB, transport = rig.link.transportFor({ rig.managerARef }),
                authorizePeer = { _, _ -> true }, clock = { rig.now },
                actor = ManualExec("rb-actor"), lane = ManualExec("rb-lane"),
            )
        }
        val state = reborn.currentState()!!
        assertTrue("no tombstone for a card that never lived in the store", state.manualRemoved.isEmpty())
        assertNotNull("the card is still there", state.cards[cardKey])
    }

    @Test
    fun b1_a_hand_removal_is_on_disk_before_the_debounce_so_a_kill_cannot_bring_the_card_back() {
        val rig = Rig()
        rig.portA.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.currentState() // state exists
        val savesBefore = rig.persistA.saves
        rig.portA.resumes.remove(-202)
        rig.managerARef.onLocalResumeRemovedForTest(-202, finishedByPlayer = false, nowMs = 5_000L)
        rig.actorA.drain(advanceMs = 0L)
        assertTrue("persisted immediately", rig.persistA.saves > savesBefore)
        val reborn = restart(rig)
        val key = progressCardKey("P", "https://media.example/show?opaque=1")
        assertTrue("tombstone survived the kill", reborn.currentState()!!.manualRemoved.containsKey(key))
    }

    @Test
    fun b1_a_mass_difference_is_a_real_restore_and_rebuilds_undated_with_a_backup() {
        val rig = Rig()
        for (i in 0 until 12) {
            rig.portA.seed(parentId = 100 + i, url = "https://media.example/s$i")
            rig.portA.resumes[100 + i] = ProgressStoredResume(100 + i, 200 + i, 1, 1, 1_000L + i, false)
            rig.portA.positions[200 + i] = ProgressStoredPosition(10_000L + i, 300_000L)
        }
        rig.managerARef.currentState()
        rig.managerARef.onLocalPosWriteForTest(200, 20_000L, 300_000L, 3_000L)
        rig.portA.positions[200] = ProgressStoredPosition(20_000L, 300_000L)
        rig.link.pump()
        val backups = rig.persistA.backupCount("profile")
        for (i in 0 until 12) {
            rig.portA.resumes[100 + i] = ProgressStoredResume(100 + i, 200 + i, 1, 1, 50L + i, false)
            rig.portA.positions[200 + i] = ProgressStoredPosition(250_000L + i, 300_000L)
        }
        val state = restart(rig).currentState()!!
        assertTrue("everything undated after a real restore", state.positions.values.none { it.dated })
        assertEquals(backups + 1, rig.persistA.backupCount("profile"))
    }

    @Test
    fun b2_events_of_another_account_are_dropped_and_the_old_accounts_unsaved_state_is_flushed_first() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 1, 1, 1_000L, accountKey = "profile")
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 1, 1, 1_000L, false)
        rig.managerARef.onLocalPosWriteForTest(-1001, 33_000L, 300_000L, 1_100L, accountKey = "profile")
        rig.actorA.drain(advanceMs = 0L) // dated state in memory, debounced save pending
        assertNull("not on disk yet", rig.persistA.load("profile")?.state?.positions?.values?.singleOrNull { it.dated })
        rig.profile = "other" // account switched with the save still pending
        rig.managerARef.onLocalPosWriteForTest(-1001, 77_000L, 300_000L, 1_200L, accountKey = "profile") // queued late
        rig.managerARef.onLocalPosWriteForTest(-5001, 12_000L, 300_000L, 1_300L, accountKey = "other")
        rig.actorA.drain(advanceMs = 0L)
        val saved = rig.persistA.load("profile")!!
        assertEquals("old account flushed under its own key", 33_000L, saved.state.positions.values.single { it.dated }.positionMs)
        val otherState = rig.managerARef.currentState()!!
        assertTrue("the late event of the old account never lands in the new one", otherState.positions.values.none { it.positionMs == 77_000L })
        assertTrue(rig.portA.positions[-1001]?.positionMs != 77_000L)
    }

    @Test
    fun a_queued_finish_is_applied_as_a_finish_even_when_an_apply_runs_first() {
        val rig = Rig()
        rig.portA.seed(); rig.portB.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 1_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 1_000L, false)
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 900L)
        rig.portB.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 900L, false)
        rig.connect()
        // An entry page for the same card is already queued on A when the player finishes the show.
        val entry = com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage("fin", 0, false, cards = listOf(cardWire(-202, -1001, 2, 1_500L)))
        rig.managerARef.onProgressPayload("peer", "tok", 1L, entry)
        rig.portA.resumes.remove(-202)
        rig.managerARef.onLocalResumeRemovedForTest(-202, finishedByPlayer = true, nowMs = 9_000L)
        rig.link.pump()
        assertTrue("finish is not a local tombstone", rig.managerARef.currentState()!!.manualRemoved.isEmpty())
        assertTrue("nor a raw tombstone", rig.managerARef.currentPersisted()!!.rawManualRemoved.isEmpty())
        assertNull("the finish synced to the other device", rig.portB.resumes[-202])
    }

    @Test
    fun a_deleted_account_loses_its_state_and_backups() {
        val rig = Rig()
        rig.portA.seed()
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerARef.currentState()
        rig.connect(); rig.link.pump()
        assertNotNull(rig.persistA.load("profile"))
        assertNotNull(rig.persistA.firstBackup("profile"))
        rig.managerARef.onAccountDeleted("profile")
        rig.actorA.drain()
        assertNull(rig.persistA.load("profile"))
        assertNull(rig.persistA.firstBackup("profile"))
        assertEquals(0, rig.persistA.backupCount("profile"))
    }

    @Test
    fun failed_sends_are_retried_three_times_five_seconds_apart_then_the_next_trigger_restarts_the_round() {
        val rig = Rig()
        rig.portA.seed()
        rig.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig.managerA = rig.managerARef; rig.managerB = rig.managerBRef
        rig.link.failAll = true
        rig.managerARef.onProgressSessionOpened("peer", "tok", 1L)
        fun round() { rig.actorA.drain(advanceMs = 5_000L); rig.laneA.drain(); rig.actorA.drain() }
        round(); round() // attempts 1 and 2 fail
        rig.link.failAll = false
        round() // the third try goes through without any new trigger
        assertTrue("third try delivered", rig.link.sentSummaryPages > 0)

        val rig2 = Rig()
        rig2.portA.seed()
        rig2.managerARef.let { } // keep lazy order explicit
        rig2.managerARef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 2_000L)
        rig2.portA.resumes[-202] = ProgressStoredResume(-202, -1001, 2, 1, 2_000L, false)
        rig2.managerA = rig2.managerARef; rig2.managerB = rig2.managerBRef
        rig2.link.failAll = true
        rig2.managerARef.onProgressSessionOpened("peer", "tok", 1L)
        repeat(5) { rig2.actorA.drain(advanceMs = 5_000L); rig2.laneA.drain(); rig2.actorA.drain() }
        assertEquals("three tries then it stops", 0, rig2.actorA.pendingTimers())
        rig2.link.failAll = false
        rig2.managerARef.onLocalPosWriteForTest(-1001, 40_000L, 300_000L, 3_000L)
        rig2.actorA.drain(advanceMs = 2_000L); rig2.laneA.drain()
        assertTrue("next trigger restarts the round", rig2.link.sentSummaryPages > 0)
    }

    @Test
    fun never_paired_player_events_scan_and_write_nothing() {
        TvLinkProgressHooks.clear()
        val rig = Rig()
        rig.managerARef.onPlayerActive(-1001)
        rig.managerARef.onPlayerClosed()
        rig.actorA.drain(advanceMs = 10_000L)
        assertNull(rig.persistA.load("profile"))
        assertEquals(0, rig.persistA.saves)
    }
}
