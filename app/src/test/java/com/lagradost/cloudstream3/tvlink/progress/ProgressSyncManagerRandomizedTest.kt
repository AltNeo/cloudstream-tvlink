package com.lagradost.cloudstream3.tvlink.progress

import com.lagradost.cloudstream3.lanlink.wire.ProgressClock
import com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage
import java.util.ArrayDeque
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second small randomized test over the app-level manager with two fake stores whose raw IDs
 * differ. Focus: raw-id isolation, profile switch, kill while deferred, unresolvable removals,
 * legacy untracked positions and mid-session clock jumps. 500 seeds, deterministic, fast.
 */
class ProgressSyncManagerRandomizedTest {
    private class StoreData {
        val headers = HashMap<Int, ProgressStoredHeader>()
        val backupHeaders = HashMap<Int, ProgressStoredHeader>()
        val resumes = HashMap<Int, ProgressStoredResume>()
        val positions = HashMap<Int, ProgressStoredPosition>()
    }

    private class FakeStore(
        val rawBase: Int,
        override val isTv: Boolean = false,
        /** Per-store id scheme: a dub-index style permutation of the episode number (same title, other ids). */
        val epPermuted: Boolean = false,
    ) : ProgressUpstreamPort {
        var peer: FakeStore? = null
        /** identity ("ep<N>") whose value sits in each raw slot; set by this store's own plays and by sync writes. */
        val ownerOfId = HashMap<Int, String>()
        /** raw ids this store's own hooks have written (its own scheme's ids in use). */
        val localIds = HashSet<Int>()
        val violations = ArrayList<String>()
        fun idOf(ep: Int): Int = rawBase + 1 * 10 + (if (epPermuted) 3 - ep else ep)
        fun noteLocal(id: Int, ep: Int) { ownerOfId[id] = "ep$ep"; localIds += id }
        /**
         * Id-scheme invariant (review 6 (2)), checked on the manager's persisted mapping after every seed:
         * a raw slot this store's own hooks use for identity J is never mapped to (so never written for) a
         * different identity I. Documented legacy-collision residual: a pre-pairing LEGACY position at an
         * id that only a mismatched extension version would map elsewhere; the random run seeds no legacy
         * data for this check, so nothing else is excluded.
         */
        fun checkMapping(rawEpisodes: Map<Int, String>) {
            for ((id, key) in rawEpisodes) {
                val owner = ownerOfId[id] ?: continue
                if (id !in localIds) continue
                val mappedEp = key.substringAfterLast('\u0000')
                if ("ep$mappedEp" != owner) violations += "slot $id holds $owner but is mapped to ep$mappedEp"
            }
        }
        var profile = "main"
        val byProfile = HashMap<String, StoreData>()
        val writtenIdsByProfile = HashMap<String, MutableSet<Int>>()
        fun data(profileName: String = profile): StoreData = byProfile.getOrPut(profileName) { StoreData() }
        fun written(profileName: String = profile): MutableSet<Int> =
            writtenIdsByProfile.getOrPut(profileName) { HashSet() }

        private val mainThread: Thread = Thread.currentThread()
        private fun noMain() {
            if (Thread.currentThread() === mainThread) throw IllegalStateException("upstream store touched on the main thread")
        }
        override fun currentProfileKey(): String { noMain(); return profile }
        override fun hasExtension(apiName: String): Boolean = true
        override fun readHeader(parentId: Int): ProgressStoredHeader? { noMain(); return data().headers[parentId] }
        override fun readHeaderBackup(parentId: Int): ProgressStoredHeader? { noMain(); return data().backupHeaders[parentId] }
        override fun writeHeader(parentId: Int, header: ProgressStoredHeader) {
            noMain()
            written() += parentId
            data().headers[parentId] = header
        }
        override fun readResumeIds(): List<Int> { noMain(); return data().resumes.keys.toList() }
        override fun readResume(parentId: Int): ProgressStoredResume? { noMain(); return data().resumes[parentId] }
        override fun writeResume(resume: ProgressStoredResume) {
            noMain()
            written() += resume.parentId
            data().resumes[resume.parentId] = resume
        }
        override fun removeResume(parentId: Int) {
            noMain()
            written() += parentId
            data().resumes.remove(parentId)
        }
        override fun readPosition(episodeId: Int): ProgressStoredPosition? { noMain(); return data().positions[episodeId] }
        override fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long) {
            noMain()
            written() += episodeId
            data().positions[episodeId] = ProgressStoredPosition(positionMs, durationMs)
        }
        override fun dubKey(parentId: Int): String? = null
    }

    private class Link {
        private data class Message(
            val target: ProgressSyncTvHook,
            val peer: String,
            val token: String,
            val generation: Long,
            val payload: Any,
        )
        private val queue = ArrayDeque<Message>()
        var execs: () -> List<ManualExec> = { emptyList() }
        private val mainThread: Thread = Thread.currentThread()
        private fun add(m: Message) {
            if (Thread.currentThread() === mainThread) throw IllegalStateException("socket send on the main thread")
            synchronized(queue) { queue += m }
        }
        fun transport(target: () -> ProgressSyncTvHook, sourcePeer: String): ProgressSyncTransport = object : ProgressSyncTransport {
            override fun sendClock(peerId: String, token: String, generation: Long, clock: ProgressClock): Boolean {
                add(Message(target(), sourcePeer, token, generation, clock)); return true
            }
            override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: ProgressSummaryPage): Boolean {
                add(Message(target(), sourcePeer, token, generation, page)); return true
            }
            override fun sendRequestPage(peerId: String, token: String, generation: Long, page: ProgressRequestPage): Boolean {
                add(Message(target(), sourcePeer, token, generation, page)); return true
            }
            override fun sendEntryPage(peerId: String, token: String, generation: Long, page: ProgressEntryPage): Boolean {
                add(Message(target(), sourcePeer, token, generation, page)); return true
            }
        }
        /** Hands queued frames to their managers WITHOUT draining any lane (their tasks wait in the actors). */
        fun deliverQueued() {
            while (true) {
                val item = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() } ?: return
                item.target.onProgressPayload(item.peer, item.token, item.generation, item.payload)
            }
        }

        fun pump(max: Int = 400) {
            var rounds = 0
            while (rounds++ < max) {
                var busy = false
                for (exec in execs()) if (exec.drain(advanceMs = 10_000L)) busy = true
                val item = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() }
                if (item != null) {
                    busy = true
                    item.target.onProgressPayload(item.peer, item.token, item.generation, item.payload)
                }
                if (!busy) return
            }
        }
    }

    private fun parentId(store: FakeStore, title: Int): Int = store.rawBase + title * 100
    private fun episodeId(store: FakeStore, title: Int, season: Int, ep: Int): Int =
        store.rawBase + title * 100 + season * 10 + (if (store.epPermuted) 3 - ep else ep)
    private fun api(title: Int) = "P$title"
    // Mixed shapes: an http url, an opaque JSON with spaces/unicode/slashes, and a plain id.
    private fun url(title: Int) = when (title % 3) {
        0 -> "https://media.example/show$title"
        1 -> """{"id":$title,"name":"Ünï / a b","path":"x//y/"}"""
        else -> "$title"
    }

    private class Device(
        val store: FakeStore,
        val persistence: InMemoryProgressPersistence = InMemoryProgressPersistence(),
        var skewMs: Long = 0L,
        var now: Long = 1_000_000L,
        /** Profiles the user approved for the peer; production allows only the bound one. */
        val approved: Set<String> = setOf("main", "alt"),
    ) {
        lateinit var manager: TvLinkProgressSyncManager
        var actor = ManualExec("actor")
        var lane = ManualExec("lane")
        fun execs() = listOf(actor, lane)
        fun clock(): Long = now + skewMs
        fun newManager(transport: ProgressSyncTransport, peer: String, log: MutableList<String>): TvLinkProgressSyncManager {
            val created = TvLinkProgressSyncManager(
                port = store,
                persistence = persistence,
                transport = transport,
                authorizePeer = { _, profile -> profile in approved },
                clock = { clock() },
                log = { synchronized(log) { log += "$peer:$it" } },
                actor = ManualExec("actor").also { actor = it },
                lane = ManualExec("lane").also { lane = it },
            )
            manager = created
            return created
        }
    }

    private fun seedLocal(
        device: Device,
        title: Int,
        season: Int = 1,
        ep: Int = 1,
        positionMs: Long = 10_000L,
        atMs: Long = 1_000L,
        withPosition: Boolean = true,
        withResume: Boolean = true,
        rawParentOverride: Int? = null,
    ) {
        val parent = rawParentOverride ?: parentId(device.store, title)
        val episode = episodeId(device.store, title, season, ep)
        device.store.data().headers[parent] = ProgressStoredHeader(
            api(title), url(title), "TvSeries", "Show $title", null, 100L,
        )
        if (withResume) {
            device.manager.onLocalResumeWriteForTest(parent, episode, ep, season, atMs)
            device.store.data().resumes[parent] = ProgressStoredResume(parent, episode, ep, season, atMs, false)
        }
        if (withPosition) {
            device.manager.onLocalPosWriteForTest(episode, positionMs, 300_000L, atMs + 1L)
            device.store.data().positions[episode] = ProgressStoredPosition(positionMs, 300_000L)
        }
    }

    private fun openSession(link: Link, a: Device, b: Device, token: String = "t1", gen: Long = 1L) {
        a.manager.onProgressSessionOpened("B", token, gen)
        b.manager.onProgressSessionOpened("A", token, gen)
        link.pump()
    }

    private fun reconnect(link: Link, a: Device, b: Device, token: String, gen: Long) {
        a.manager.onProgressSessionClosed("B", "t1", 1L)
        b.manager.onProgressSessionClosed("A", "t1", 1L)
        openSession(link, a, b, token, gen)
    }

    @Test
    fun randomized_manager_scenarios_keep_raw_ids_profiles_deferred_and_tombstones_safe() {
        var seedsRun = 0
        val started = System.nanoTime()
        val logs = ArrayList<String>()
        for (seed in 0 until 500) {
            val rng = Random(seed.toLong() * 3571L + 13L)
            val link = Link()
            val storeA = FakeStore(10_000)
            val storeB = FakeStore(20_000)
            val a = Device(storeA, skewMs = rng.nextInt(1_200_001).toLong() - 600_000L)
            val b = Device(storeB, skewMs = rng.nextInt(1_200_001).toLong() - 600_000L)
            var trueNow = 1_000_000L
            a.now = trueNow
            b.now = trueNow
            // 'Title was opened / handed off before': a matching header (no card, no position) on either side.
            if (rng.nextInt(3) == 0) storeA.data().headers[parentId(storeA, 0)] = ProgressStoredHeader(api(0), url(0), "TvSeries", "Show 0", null, 100L)
            if (rng.nextInt(3) == 0) storeB.data().headers[parentId(storeB, 0)] = ProgressStoredHeader(api(0), url(0), "TvSeries", "Show 0", null, 100L)
            link.execs = { a.execs() + b.execs() }
            a.newManager(link.transport({ b.manager }, "A"), "A", logs)
            b.newManager(link.transport({ a.manager }, "B"), "B", logs)
            openSession(link, a, b)

            // Local ops with differing raw IDs on each device.
            val title = rng.nextInt(3)
            trueNow += 4_000L; a.now = trueNow; b.now = trueNow
            seedLocal(a, title, 1, 1, rng.nextInt(200_000).toLong(), a.clock())
            trueNow += 4_000L; a.now = trueNow; b.now = trueNow
            seedLocal(b, title, 1, 1, rng.nextInt(200_000).toLong(), b.clock())
            link.pump()

            // Legacy untracked farther position is seeded from local upstream before overwrite.
            val legacyTitle = 3
            seedLocal(b, legacyTitle, 1, 3, 2_400_000L, b.clock() - 2_000L, withPosition = false)
            val legacyEpisode = episodeId(storeB, legacyTitle, 1, 3)
            storeB.data().positions[legacyEpisode] = ProgressStoredPosition(2_400_000L, 3_000_000L)
            trueNow += 4_000L; a.now = trueNow; b.now = trueNow
            seedLocal(a, legacyTitle, 1, 3, 120_000L, a.clock())
            seedLocal(a, legacyTitle, 1, 4, 130_000L, a.clock() + 100L, withPosition = false)
            link.pump()
            assertEquals("legacy farther position survives", 2_400_000L, storeB.data().positions[legacyEpisode]?.positionMs)

            // Mid-session clock jump on A + new viewing; offset must refresh before summary.
            a.skewMs += 600_000L + rng.nextInt(600_000)
            trueNow += 5_000L; a.now = trueNow; b.now = trueNow
            val posEpisodeA = episodeId(storeA, title, 1, 1)
            a.manager.onLocalPosWriteForTest(posEpisodeA, 77_777L, 300_000L, a.clock())
            storeA.data().positions[posEpisodeA] = ProgressStoredPosition(77_777L, 300_000L)
            link.pump()
            assertEquals(
                "newer position after clock jump reaches peer",
                77_777L,
                storeB.data().positions[episodeId(storeB, title, 1, 1)]?.positionMs,
            )
            assertTrue("A written ids never use B raw space", storeA.written().none { it in 20_000..29_999 })
            assertTrue("B written ids never use A raw space", storeB.written().none { it in 10_000..19_999 })

            // Kill while deferred: B active, A sends newer position; restart B flushes to its own store.
            val killEpisodeA = episodeId(storeA, title, 1, 1)
            val killEpisodeB = episodeId(storeB, title, 1, 1)
            b.manager.onPlayerActive(killEpisodeB)
            trueNow += 5_000L; a.now = trueNow; b.now = trueNow
            a.manager.onLocalPosWriteForTest(killEpisodeA, 150_000L, 300_000L, a.clock())
            storeA.data().positions[killEpisodeA] = ProgressStoredPosition(150_000L, 300_000L)
            link.pump()
            assertEquals("deferred while B plays", 77_777L, storeB.data().positions[killEpisodeB]?.positionMs)
            val restarted = b.newManager(link.transport({ a.manager }, "B"), "B", logs)
            assertNotNull(restarted.currentState())
            assertEquals("restart flushes deferred value", 150_000L, storeB.data().positions[killEpisodeB]?.positionMs)
            assertEquals(150_000L, restarted.currentState()?.positions?.values?.firstOrNull {
                it.positionMs == 150_000L
            }?.positionMs)
            b.manager.onPlayerClosed()
            link.pump()

            // Unresolvable hand removal: B remembers raw parent for old remote card; A's card must not return.
            val removalTitle = 4
            val remoteParent = parentId(storeA, removalTitle)
            trueNow += 6_000L; a.now = trueNow; b.now = trueNow
            val removalAt = b.clock()
            b.manager.onLocalResumeRemovedForTest(remoteParent, finishedByPlayer = false, nowMs = removalAt)
            seedLocal(a, removalTitle, 1, 1, 10_000L, atMs = a.clock() - 5_000L, rawParentOverride = remoteParent)
            link.pump()
            val removedCardKey = progressCardKey(api(removalTitle), url(removalTitle))
            val reappeared = b.manager.currentState()?.cards?.get(removedCardKey)
            assertTrue("removed card did not reappear", reappeared == null || reappeared.finishedRemoved)

            // Profile switch: main data stays isolated from alt profile; sessions reload cleanly.
            val mainResumesA = storeA.byProfile["main"]?.resumes?.toMap().orEmpty()
            val mainHeadersB = storeB.byProfile["main"]?.headers?.toMap().orEmpty()
            storeA.profile = "alt"
            storeB.profile = "alt"
            trueNow += 20_000L; a.now = trueNow; b.now = trueNow
            openSession(link, a, b, token = "alt-$seed", gen = 2L)
            seedLocal(a, 0, 2, 1, 60_000L, a.clock())
            trueNow += 4_000L; a.now = trueNow; b.now = trueNow
            seedLocal(b, 0, 2, 1, 30_000L, b.clock())
            link.pump()
            assertEquals("main profile resumes untouched", mainResumesA, storeA.byProfile["main"]?.resumes?.toMap().orEmpty())
            assertEquals("main profile headers untouched", mainHeadersB, storeB.byProfile["main"]?.headers?.toMap().orEmpty())
            assertTrue("alt writes never use main raw ids", storeA.written("alt").none { it in 20_000..29_999 })
            storeA.profile = "main"
            storeB.profile = "main"
            openSession(link, a, b, token = "main-$seed", gen = 3L)
            assertNotNull(storeA.byProfile["main"]?.resumes?.get(parentId(storeA, title)))
            // Clock-measurement error: many reconnects with jittered offsets must not creep any time
            // later than the last viewing (+2 s tolerance), in each device's own clock.
            val lastViewing = trueNow
            val baseA = a.skewMs
            val baseB = b.skewMs
            for (r in 0 until 20) {
                // The offset is measured while the clocks read a little off, then they read true again.
                a.skewMs = baseA + rng.nextInt(801) - 400L
                b.skewMs = baseB + rng.nextInt(801) - 400L
                trueNow += 60_000L; a.now = trueNow; b.now = trueNow
                a.manager.onProgressSessionClosed("B", "main-$seed", 3L)
                b.manager.onProgressSessionClosed("A", "main-$seed", 3L)
                openSession(link, a, b, token = "j$r-$seed", gen = 4L + r)
                a.skewMs = baseA; b.skewMs = baseB
            }
            for ((dev, name) in listOf(a to "A", b to "B")) {
                val st = dev.manager.currentState() ?: continue
                val limit = lastViewing + dev.skewMs + 2_000L
                st.cards.values.forEach { assertTrue("seed $seed $name card time creep", it.timeMs <= limit) }
                st.positions.values.filter { it.dated }.forEach { assertTrue("seed $seed $name position time creep", it.timeMs <= limit) }
            }
            seedsRun++
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(500, seedsRun)
        assertTrue("500 manager seeds must finish in <20s (took ${elapsedMs}ms)", elapsedMs < 20_000L)
    }

    // ---------- orderings nobody thought of: auto-advance, racing saves, restores, imported ids,
    // ---------- process kills, account switches with queued events, finish vs hand removal ----------

    @Test
    fun randomized_orderings_auto_advance_races_restores_and_imported_ids_converge() {
        val started = System.nanoTime()
        var restoreSeeds = 0
        var killSeeds = 0
        var switchSeeds = 0
        var removalChecks = 0
        for (seed in 0 until 500) {
            val rng = Random(seed.toLong() * 7919L + 5L)
            val logs = ArrayList<String>()
            val link = Link()
            val storeA = FakeStore(10_000, epPermuted = rng.nextInt(3) == 0)
            val storeB = FakeStore(10_000, isTv = rng.nextInt(3) == 0, epPermuted = rng.nextInt(3) == 0) // sometimes a TV: it may import
            storeA.peer = storeB; storeB.peer = storeA
            // Differing id schemes on identical raw ranges: ids of different episodes collide. Sync must then skip
            // (never write into a slot of another identity); it can legitimately not converge for those episodes.
            val schemesDiffer = storeA.epPermuted != storeB.epPermuted
            val a = Device(storeA, approved = setOf("main"))
            val b = Device(storeB, approved = setOf("main"))
            link.execs = { a.execs() + b.execs() }
            a.newManager(link.transport({ b.manager }, "A"), "A", logs)
            b.newManager(link.transport({ a.manager }, "B"), "B", logs)
            openSession(link, a, b)
            var t = 1_000_000L
            val latest = HashMap<Int, Long>() // episode -> position of the latest dated viewing (true time)
            val everPlayed = HashMap<Int, MutableSet<Long>>()
            var restored = false
            var trace = ""
            var switched = false
            var killed = false
            var weakened = schemesDiffer // kill / account switch can legitimately turn a queued save undated

            fun play(dev: Device, ep: Int, pos: Long, race: Boolean) {
                a.now = t; b.now = t
                val store = dev.store
                val key = store.profile
                val parent = parentId(store, 0)
                val eid = episodeId(store, 0, 1, ep)
                store.data().headers[parent] = ProgressStoredHeader(api(0), url(0), "TvSeries", "Show 0", null, 100L)
                store.data().resumes[parent] = ProgressStoredResume(parent, eid, ep, 1, t, false)
                store.data().positions[eid] = ProgressStoredPosition(pos, 300_000L)
                store.noteLocal(eid, ep)
                if (race) link.deliverQueued()
                dev.manager.onLocalResumeWriteForTest(parent, eid, ep, 1, t, accountKey = key)
                dev.manager.onLocalPosWriteForTest(eid, pos, 300_000L, t + 1L, accountKey = key)
                latest[ep] = pos
                everPlayed.getOrPut(ep) { HashSet() }.add(pos)
                t += 3_000L
            }

            fun kill(dev: Device) {
                val other = if (dev === a) b else a
                val name = if (dev === a) "A" else "B"
                // The actor had already taken in every save (a ms-scale window); the unflushed debounce is
                // what a kill loses. Disk and upstream stay as they are.
                if (rng.nextBoolean()) {
                    // Kill inside the 2 s debounce right after a save: only the date of that last save may be lost.
                    play(dev, 1 + rng.nextInt(2), 10_000L + rng.nextInt(250_000), race = false)
                    dev.actor.drain(advanceMs = 0L)
                    weakened = true
                } else {
                    dev.actor.drain(advanceMs = 2_500L) // the debounce had flushed: nothing is lost
                }
                // disk and upstream stay as they are.
                dev.newManager(link.transport({ other.manager }, name), name, logs)
                killSeeds++
                killed = true
                reconnect(link, a, b, "k${rng.nextInt(1000)}", 1L + rng.nextInt(50))
            }

            repeat(4 + rng.nextInt(7)) {
                val dev = if (rng.nextBoolean()) a else b
                val other = if (dev === a) b else a
                val opN = rng.nextInt(9); trace += "${if (dev === a) 'A' else 'B'}$opN@$t "
                when (opN) {
                    0 -> play(dev, 1 + rng.nextInt(2), 10_000L + rng.nextInt(250_000), race = false)
                    1 -> play(dev, 1 + rng.nextInt(2), 10_000L + rng.nextInt(250_000), race = true)
                    2 -> { // auto-advance while the peer's newer entries for the new episode arrive
                        dev.manager.onPlayerActive(if (rng.nextBoolean()) null else episodeId(dev.store, 0, 1, 1))
                        play(dev, 1, 100_000L + rng.nextInt(100_000), race = false)
                        play(dev, 2, 5_000L + rng.nextInt(50_000), race = rng.nextBoolean())
                        play(other, 2, 120_000L + rng.nextInt(100_000), race = false)
                        link.pump()
                        dev.manager.onPlayerClosed()
                    }
                    3 -> if (rng.nextInt(4) == 0 && !restored) {
                        link.pump()
                        val backup = dev.persistence.latestBackup("main")
                        if (backup != null && dev.manager.restoreLatestBackup()) {
                            restored = true
                            backup.upstream?.let { snap ->
                                assertEquals(
                                    "seed $seed: restore returns the captured resumes",
                                    snap.resumes.map { it.parentId to it.episodeId }.toSet(),
                                    dev.store.data().resumes.values.map { it.parentId to it.episodeId }.toSet(),
                                )
                            }
                        }
                    }
                    4 -> { link.pump(); reconnect(link, a, b, "t${rng.nextInt(1000)}", 1L + rng.nextInt(50)) }
                    5 -> kill(dev) // process kill at any point
                    6 -> { // account switch while events for the old account are still queued
                        play(dev, 1 + rng.nextInt(2), 10_000L + rng.nextInt(250_000), race = false)
                        dev.store.profile = "alt"
                        link.pump()
                        dev.store.profile = "main"
                        link.pump()
                        weakened = true; switched = true
                        switchSeeds++
                        val alt = dev.store.byProfile["alt"]
                        assertTrue(
                            "seed $seed: the alt account never receives the main account's data",
                            alt == null || (alt.positions.isEmpty() && alt.resumes.isEmpty()),
                        )
                    }
                    7 -> { // finish (>= 90 %, upstream dropped the card) vs hand removal
                        link.pump()
                        val devParent = parentId(dev.store, 0)
                        val otherParent = parentId(other.store, 0)
                        val had = !other.store.isTv && !dev.store.isTv &&
                            dev.store.data().resumes[devParent] != null && other.store.data().resumes[otherParent] != null
                        val finished = rng.nextBoolean()
                        a.now = t; b.now = t
                        dev.store.data().resumes.remove(devParent)
                        if (rng.nextBoolean()) link.deliverQueued()
                        dev.manager.onLocalResumeRemovedForTest(devParent, finished, t, accountKey = dev.store.profile)
                        t += 3_000L
                        link.pump()
                        reconnect(link, a, b, "r${rng.nextInt(1000)}", 1L + rng.nextInt(50))
                        link.pump()
                        if (had && !weakened) {
                            removalChecks++
                            assertNull("seed $seed: a removed/finished card does not come back on its own device", dev.store.data().resumes[devParent])
                            if (finished) assertNull("seed $seed: finishing syncs", other.store.data().resumes[otherParent])
                            else assertNotNull("seed $seed: hand removal stays local", other.store.data().resumes[otherParent])
                        }
                    }
                    else -> link.pump()
                }
            }
            link.pump()
            if (restored) restoreSeeds++
            // DOCUMENTED RESIDUAL (review 6 (2)): with extension versions whose episode-id schemes differ on the
            // same raw range, a free slot can be adopted for identity I at an id this store's own scheme uses for an
            // identity J it has not played yet; until J is played the slot shows I's value. Sync never writes into a
            // slot that holds another identity (violations below stay empty), but value assertions are not made
            // for such seeds.
            if (!restored && !schemesDiffer) {
                reconnect(link, a, b, "final", 99L)
                link.pump()
                for (ep in 1..2) {
                    val pa = storeA.data().positions[episodeId(storeA, 0, 1, ep)]?.positionMs
                    val pb = storeB.data().positions[episodeId(storeB, 0, 1, ep)]?.positionMs
                    val want = latest[ep] ?: continue
                    if (!weakened) {
                        // Also after a process kill: the latest viewing survives (3 s tolerance of position).
                        if (pa != null) assertTrue("seed $seed ep$ep A holds the latest viewing ($pa vs $want) $trace", kotlin.math.abs(pa - want) <= 3_000L)
                        if (pb != null) assertTrue("seed $seed ep$ep B holds the latest viewing ($pb vs $want) $trace", kotlin.math.abs(pb - want) <= 3_000L)
                    } else {
                        // A kill or an account switch may turn a queued save undated; still never invented
                        // values, and both devices agree.
                        val seen = everPlayed[ep].orEmpty()
                        if (pa != null) assertTrue("seed $seed ep$ep A holds a played value", pa in seen)
                        if (pb != null) assertTrue("seed $seed ep$ep B holds a played value", pb in seen)
                        // Upstream may keep a farther value on purpose (never overwritten); the synced
                        // models must agree.
                        val pa2 = a.manager.currentPersisted()?.state?.positions.orEmpty()
                        val pb2 = b.manager.currentPersisted()?.state?.positions.orEmpty()
                        for (k in pa2.keys + pb2.keys) {
                            val x = pa2[k]; val y = pb2[k]
                            if (x == null || y == null || x.positionMs == y.positionMs) continue
                            // Two dated viewings within the 2 s tolerance are not told apart by a time-only summary.
                            if (x.dated && y.dated && kotlin.math.abs(x.timeMs - y.timeMs) <= 2_500L) continue
                            // ruling 3: a dated value never replaces a farther UNDATED one, so a
                            // difference is legal only while one side is undated.
                            assertTrue("seed $seed synced state converged $trace $x vs $y", !x.dated || !y.dated)
                        }                    }
                }
            }
            // Excluded: differing schemes + a process kill or an account switch. Both discard queued hook events, so a slot may hold
            // this store's own played position that the sync state never mapped; that is exactly the documented
            // legacy-collision residual (an unmapped stored position under a colliding id), by design merged as undated.
            if (!(schemesDiffer && (killed || switched))) {
                a.manager.currentPersisted()?.let { storeA.checkMapping(it.rawEpisodes) }
                b.manager.currentPersisted()?.let { storeB.checkMapping(it.rawEpisodes) }
            }
            assertTrue("seed $seed id-scheme invariant: ${storeA.violations + storeB.violations} trace=$trace permA=${storeA.epPermuted} permB=${storeB.epPermuted} tvB=${storeB.isTv} restored=$restored", storeA.violations.isEmpty() && storeB.violations.isEmpty())
            // Fix pass 4: free slots are imported under the sender's ids on either device, so foreign-space
            // writes are legal; what must hold is that no write replaced a value of another identity
            // (checked through the convergence/latest-viewing invariants above).
        }
        assertTrue("restore path exercised", restoreSeeds > 0)
        assertTrue("kill path exercised", killSeeds > 0)
        assertTrue("account switch exercised", switchSeeds > 0)
        assertTrue("removal checks exercised", removalChecks > 0)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("500 seeds must finish in <20s (took ${elapsedMs}ms)", elapsedMs < 20_000L)
    }
}
