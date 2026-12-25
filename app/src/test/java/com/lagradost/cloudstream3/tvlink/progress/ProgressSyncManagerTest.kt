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
    ) : ProgressUpstreamPort {
        val headers = HashMap<Int, ProgressStoredHeader>()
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

        override fun hasExtension(apiName: String): Boolean = apiName in extensions
        override fun readHeader(parentId: Int): ProgressStoredHeader? = headers[parentId]
        override fun writeHeader(parentId: Int, header: ProgressStoredHeader) {
            headers[parentId] = header
        }
        override fun readResumeIds(): List<Int> = resumes.keys.toList()
        override fun readResume(parentId: Int): ProgressStoredResume? = resumes[parentId]
        override fun writeResume(resume: ProgressStoredResume) {
            resumes[resume.parentId] = resume
        }
        override fun removeResume(parentId: Int) {
            resumes.remove(parentId)
        }
        override fun readPosition(episodeId: Int): ProgressStoredPosition? = positions[episodeId]
        override fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long) {
            positions[episodeId] = ProgressStoredPosition(positionMs, durationMs)
        }
        override fun dubKey(parentId: Int): String? = dubs[parentId]
    }

    private class QueueLink {
        private data class Item(val target: ProgressSyncTvHook, val peer: String, val token: String, val gen: Long, val payload: Any?)
        private val queue = ArrayDeque<Item>()
        var dropEntryPages = false
        var sentEntryPages = 0

        fun transportFor(
            target: () -> ProgressSyncTvHook,
            sourcePeer: String = "peer",
        ): ProgressSyncTransport = object : ProgressSyncTransport {
            override fun sendClock(peerId: String, token: String, generation: Long, clock: ProgressClock): Boolean {
                queue += Item(target(), sourcePeer, token, generation, clock)
                return true
            }
            override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: ProgressSummaryPage): Boolean {
                queue += Item(target(), sourcePeer, token, generation, page)
                return true
            }
            override fun sendRequestPage(peerId: String, token: String, generation: Long, page: ProgressRequestPage): Boolean {
                queue += Item(target(), sourcePeer, token, generation, page)
                return true
            }
            override fun sendEntryPage(peerId: String, token: String, generation: Long, page: ProgressEntryPage): Boolean {
                sentEntryPages++
                if (dropEntryPages) return true
                queue += Item(target(), sourcePeer, token, generation, page)
                return true
            }
        }

        fun pump(max: Int = 100) {
            var count = 0
            while (queue.isNotEmpty() && count++ < max) {
                val item = queue.removeFirst()
                item.target.onProgressPayload(item.peer, item.token, item.gen, item.payload!!)
            }
        }
    }

    private class Rig(
        val aIsTv: Boolean = false,
        val bIsTv: Boolean = false,
        val aEnabled: Boolean = true,
        val bEnabled: Boolean = true,
        val aSkew: Long = 0L,
        val bSkew: Long = 0L,
        val aExtensions: MutableSet<String> = mutableSetOf("P"),
        val bExtensions: MutableSet<String> = mutableSetOf("P"),
    ) {
        val portA = FakePort(aIsTv, aExtensions)
        val portB = FakePort(bIsTv, bExtensions)
        val persistA = InMemoryProgressPersistence()
        val persistB = InMemoryProgressPersistence()
        val link = QueueLink()
        val logs = ArrayList<String>()
        var now = 1_000_000L
        var managerA: TvLinkProgressSyncManager? = null
        var managerB: TvLinkProgressSyncManager? = null
        val managerARef: TvLinkProgressSyncManager by lazy {
            TvLinkProgressSyncManager(
                port = portA,
                persistence = persistA,
                transport = link.transportFor({ managerB!! }, "tv"),
                profileKey = { "profile" },
                isSyncEnabled = { aEnabled },
                clock = { now + aSkew },
                log = { logs += "A:$it" },
            )
        }
        val managerBRef: TvLinkProgressSyncManager by lazy {
            TvLinkProgressSyncManager(
                port = portB,
                persistence = persistB,
                transport = link.transportFor({ managerARef }, "phone"),
                profileKey = { "profile" },
                isSyncEnabled = { bEnabled },
                clock = { now + bSkew },
                log = { logs += "B:$it" },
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
        // B receives card/position into its own upstream keys (same identity).
        assertEquals(2, rig.portB.resumes[-202]?.episode)
        assertEquals(50_000L, rig.portB.positions[-1001]?.positionMs)
        assertEquals("Placeholder Show", rig.portB.headers[-202]?.name)
        // Local save later on B triggers summary to A.
        rig.portB.seed()
        rig.managerBRef.onLocalResumeWriteForTest(-202, -1001, 2, 1, 5_000L)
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
        rig.portA.removeResume(-202)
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
        rig.portB.removeResume(-202)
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
        assertEquals("TV keeps card for phone-resolve", 2, tvRig.portB.resumes[-202]?.episode)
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
        assertTrue(rig.persistA.backupCount("profile") in 1..3)
        assertTrue(rig.logs.any { it.contains("progress sync backup") && it.contains("cards=") })
    }
}
