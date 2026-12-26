package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.tvlink.progress.ProgressStoredHeader
import com.lagradost.cloudstream3.tvlink.progress.ProgressStoredPosition
import com.lagradost.cloudstream3.tvlink.progress.ProgressStoredResume
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Real session wiring (TvLinkReceiverSessionPort + phone runtime + noise sockets) with the real progress
 * managers over fake DataStores. Any store or socket touch on the designated main thread throws.
 */
class TvLinkProgressSimulationTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)
    @get:Rule val folder = TemporaryFolder()

    private suspend fun until(timeoutMs: Long = 8_000L, what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timeout: $what")
            delay(10)
        }
    }

    private fun header(url: String) = ProgressStoredHeader("P", url, "TvSeries", "Placeholder Show", null, 100L)
    private val urlX = "https://media.example/showx"
    private val urlY = "https://media.example/showy"

    @Test
    fun closing_the_phone_session_from_main_never_waits_for_a_progress_writer_stuck_in_a_socket_write() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder())
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.atomic.AtomicInteger(0)
        val previous = com.lagradost.cloudstream3.tvlink.TvLinkSocketWriteGuard.beforeSocketWrite
        try {
            f.withProgress = true
            f.phoneProgressStore.headers[100] = header(urlX)
            f.phoneProgressStore.resumes[100] = ProgressStoredResume(100, 1002, 2, 1, 4_000L, false)
            f.phoneProgressStore.positions[1002] = ProgressStoredPosition(50_000L, 300_000L)
            f.start()
            until(what = "first session open") { f.phoneProgressOpened.isNotEmpty() }
            val main = Thread.currentThread()
            // From now on every socket write off the main thread hangs, like a stalled peer.
            com.lagradost.cloudstream3.tvlink.TvLinkSocketWriteGuard.beforeSocketWrite = {
                if (Thread.currentThread() !== main) { entered.incrementAndGet(); release.await(10, TimeUnit.SECONDS) }
            }
            f.phoneProgressStore.positions[1002] = ProgressStoredPosition(80_000L, 300_000L)
            f.phoneProgress!!.onLocalPosWriteForTest(1002, 80_000L, 300_000L, System.currentTimeMillis())
            until(what = "a writer is stuck in a socket write") { entered.get() > 0 }
            // A watchdog frees the writers after 3 s so a regression fails the timing assertion instead of hanging.
            Thread { Thread.sleep(3_000L); release.countDown() }.apply { isDaemon = true; start() }
            val started = System.nanoTime()
            f.phoneRuntime.close() // designated main thread
            val tookMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("closing from main must not wait for a stuck writer (took $tookMs ms)", tookMs < 50L)
        } finally {
            release.countDown()
            com.lagradost.cloudstream3.tvlink.TvLinkSocketWriteGuard.beforeSocketWrite = previous
            f.close()
        }
    }

    @Test
    fun tv_hook_sees_open_before_any_payload_and_close_never_overtakes_open() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder())
        try {
            f.withProgress = true
            // The phone has data, so its first clock/summary goes out the moment the session opens.
            f.phoneProgressStore.headers[100] = header(urlX)
            f.phoneProgressStore.resumes[100] = ProgressStoredResume(100, 1002, 2, 1, 4_000L, false)
            f.phoneProgressStore.positions[1002] = ProgressStoredPosition(50_000L, 300_000L)
            f.start()
            until(what = "tv received frames") { f.tvProgressEvents.any { it.startsWith("payload:") } }
            repeat(2) { f.takeLinkDown(); f.restoreLink() }
            until(what = "second round of frames") { f.tvProgressEvents.count { it.startsWith("open:") } >= 3 }
            val seen = HashSet<String>(); val closed = HashSet<String>()
            for (e in f.tvProgressEvents.toList()) {
                val (kind, token) = e.split(":", limit = 2)
                when (kind) {
                    "open" -> seen += token
                    "payload" -> assertTrue("payload before open for $token: ${f.tvProgressEvents}", token in seen && token !in closed)
                    "close" -> { assertTrue("close overtook open for $token", token in seen); closed += token }
                }
            }
        } finally {
            f.close()
        }
    }

    @Test
    fun every_phone_progress_session_is_closed_exactly_once_across_link_loss_and_restore() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder())
        try {
            f.withProgress = true
            f.start()
            until(what = "first session opened") { f.phoneProgressOpened.isNotEmpty() }
            repeat(2) {
                f.takeLinkDown()
                f.restoreLink()
            }
            until(what = "reopened") { f.phoneProgressOpened.size >= 3 }
            val closed = f.phoneProgressClosed.toList()
            assertEquals("no session is closed twice", closed.size, closed.toSet().size)
            val open = f.phoneProgressOpened.toSet() - closed.toSet()
            assertTrue("at most the live session is still open (was $open)", open.size <= 1)
        } finally {
            f.close()
        }
    }

    @Test
    fun different_data_on_both_sides_converges_both_directions_and_after_a_reconnect() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder())
        try {
            f.withProgress = true
            val phone = f.phoneProgressStore
            val tv = f.tvProgressStore
            // Same show X under different local ids on each device; Y only on the phone.
            phone.headers[100] = header(urlX); tv.headers[900] = header(urlX); phone.headers[200] = header(urlY)
            phone.resumes[100] = ProgressStoredResume(100, 1002, 2, 1, 4_000L, false)
            tv.resumes[900] = ProgressStoredResume(900, 5002, 2, 1, 6_000L, false)
            phone.resumes[200] = ProgressStoredResume(200, 2001, 1, 1, 3_000L, false)
            phone.positions[1002] = ProgressStoredPosition(50_000L, 300_000L)
            tv.positions[5002] = ProgressStoredPosition(90_000L, 300_000L)
            phone.positions[2001] = ProgressStoredPosition(10_000L, 300_000L)
            f.start()

            // Initial round: farther undated position wins, newest card wins, the TV imports the phone-only card.
            until(what = "initial convergence") {
                phone.positions[1002]?.positionMs == 90_000L && tv.resumes.values.any { it.episode == 1 && it.season == 1 }
            }
            assertEquals(90_000L, tv.positions[5002]?.positionMs)
            assertTrue("newest card time carried over (offset-converted)", kotlin.math.abs((phone.resumes[100]?.updateTime ?: 0L) - 6_000L) < 1_000L)

            // Phone -> TV: a dated viewing on the phone.
            phone.positions[1002] = ProgressStoredPosition(120_000L, 300_000L)
            f.phoneProgress!!.onLocalPosWriteForTest(1002, 120_000L, 300_000L, System.currentTimeMillis())
            until(what = "phone->tv") { tv.positions[5002]?.positionMs == 120_000L }

            // TV -> phone: a later rewatch from the start on the TV wins (latest viewing, not farthest).
            delay(2_200L)
            tv.positions[5002] = ProgressStoredPosition(30_000L, 300_000L)
            f.tvProgress!!.onLocalPosWriteForTest(5002, 30_000L, 300_000L, System.currentTimeMillis())
            until(what = "tv->phone") { phone.positions[1002]?.positionMs == 30_000L }

            // Link loss: both sides change while apart.
            f.takeLinkDown()
            delay(2_200L)
            phone.positions[1002] = ProgressStoredPosition(60_000L, 300_000L)
            f.phoneProgress!!.onLocalPosWriteForTest(1002, 60_000L, 300_000L, System.currentTimeMillis())
            tv.resumes.entries.firstOrNull { it.value.episode == 1 }?.key?.let { id ->
                tv.resumes.remove(id)
                f.tvProgress!!.onLocalResumeRemovedForTest(id, finishedByPlayer = true, nowMs = System.currentTimeMillis())
            }
            delay(2_200L)
            f.restoreLink()
            until(what = "converged after reconnect") {
                tv.positions[5002]?.positionMs == 60_000L && phone.resumes[200] == null
            }
            assertNull("finishing synced as a removal", phone.resumes[200])
            assertNotNull(phone.resumes[100])
            assertTrue(f.logMessages.none { it.contains("media.example") || it.contains("Placeholder") })
        } finally { f.close() }
    }

    @Test
    fun approval_starts_sync_at_once_a_profile_switch_stops_it_and_a_new_approval_restarts_it_without_reconnect() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder())
        try {
            f.withProgress = true
            f.bindingGatedProgress = true
            f.phoneProgressStore.profile = "2"; f.tvProgressStore.profile = "4"
            val phone = f.phoneProgressStore
            val tv = f.tvProgressStore
            phone.headers[100] = header(urlX); tv.headers[900] = header(urlX)
            phone.resumes[100] = ProgressStoredResume(100, 1002, 2, 1, 4_000L, false)
            tv.resumes[900] = ProgressStoredResume(900, 5002, 2, 1, 4_000L, false)
            phone.positions[1002] = ProgressStoredPosition(10_000L, 300_000L)
            tv.positions[5002] = ProgressStoredPosition(10_000L, 300_000L)
            f.start()
            val opens = f.phoneProgressOpened.size
            suspend fun phoneSaves(ms: Long) {
                delay(2_200L)
                phone.positions[1002] = ProgressStoredPosition(ms, 300_000L)
                f.phoneProgress!!.onLocalPosWriteForTest(1002, ms, 300_000L, System.currentTimeMillis())
            }
            suspend fun tvSaves(ms: Long) {
                delay(2_200L)
                tv.positions[5002] = ProgressStoredPosition(ms, 300_000L)
                f.tvProgress!!.onLocalPosWriteForTest(5002, ms, 300_000L, System.currentTimeMillis())
            }
            // Paired but not approved: nothing syncs.
            phoneSaves(20_000L); delay(1_500L)
            assertEquals(10_000L, tv.positions[5002]?.positionMs)
            // Approval while the session is already open: sync starts at once, no reconnect.
            f.seedApprovedPhoneBinding()
            until(what = "sync after approval") { tv.positions[5002]?.positionMs == 20_000L }
            // TV -> phone as well.
            tvSaves(30_000L)
            until(what = "tv->phone") { phone.positions[1002]?.positionMs == 30_000L }
            // Profile switch (the binding goes with it): nothing syncs either way.
            phone.profile = "9"; f.revokeBindings(); delay(500L)
            phone.positions[1002] = ProgressStoredPosition(55_000L, 300_000L)
            f.phoneProgress!!.onLocalPosWriteForTest(1002, 55_000L, 300_000L, System.currentTimeMillis())
            tvSaves(40_000L); delay(1_500L)
            assertEquals(40_000L, tv.positions[5002]?.positionMs)
            assertEquals(55_000L, phone.positions[1002]?.positionMs)
            // Back to the first profile and approve again: sync restarts without a reconnect (phone wins: later).
            phone.profile = "2"
            f.seedApprovedPhoneBinding()
            phoneSaves(70_000L)
            until(what = "sync after re-approval") { tv.positions[5002]?.positionMs == 70_000L }
            tvSaves(80_000L)
            until(what = "tv->phone after re-approval") { phone.positions[1002]?.positionMs == 80_000L }
            assertEquals("no reconnect was needed", opens, f.phoneProgressOpened.size)
            // Revoke and decline: stops at once and stays stopped.
            f.revokeBindings(); delay(500L)
            assertFalse("a declined approval stores nothing", f.declinedApproval())
            phoneSaves(90_000L); delay(1_500L)
            assertEquals(80_000L, tv.positions[5002]?.positionMs)
        } finally { f.close() }
    }
}
