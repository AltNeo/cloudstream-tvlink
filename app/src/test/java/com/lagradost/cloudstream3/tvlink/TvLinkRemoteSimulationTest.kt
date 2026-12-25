package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** Batch 2: phone remote + typing through the real phone and receiver runtimes (virtual clock). */
class TvLinkRemoteSimulationTest {
    @get:Rule val timeout = Timeout.seconds(45)
    @get:Rule val folder = TemporaryFolder()

    private var pump: () -> Unit = {}

    private suspend fun until(timeoutMs: Long = 5_000L, what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            pump()
            if (cond()) break
            if (System.nanoTime() >= deadline) throw AssertionError("timeout: $what")
            delay(5)
        }
    }

    /** Advances virtual time in small steps, giving the real IO threads time to run in between. */
    private suspend fun advance(f: TvLinkSimulationFixture, totalMs: Long, stepMs: Long = 100L) {
        var left = totalMs
        while (left > 0) {
            val step = minOf(stepMs, left)
            f.advanceVirtualTime(step)
            f.pumpMainQueue()
            left -= step
            delay(8)
        }
    }

    private fun List<RemoteKeySpec>.compact() = map { (if (it.down) "D" else "U") + it.key.name + it.repeatCount }

    @Test
    fun tap_without_a_player_reaches_the_tv_in_order() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            assertTrue(f.tvPlayer == null)
            f.phoneRemote.tap(RemoteKeyCode.down)
            f.phoneRemote.tap(RemoteKeyCode.ok)
            until(what = "keys") { f.remoteEnv.keys.size == 4 }
            assertEquals(listOf("Ddown0", "Udown0", "Dok0", "Uok0"), f.remoteEnv.keys.compact())
        } finally { f.close() }
    }

    @Test
    fun held_arrow_repeats_and_ok_hold_is_a_long_press_then_releases() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            f.phoneRemote.keyDown(RemoteKeyCode.ok)
            until(what = "down") { f.remoteEnv.keys.isNotEmpty() }
            advance(f, 2_000L)
            val held = f.remoteEnv.keys.toList()
            assertEquals(0, held[0].repeatCount)
            assertTrue("long press flagged on the first repeat", held[1].longPress && held[1].repeatCount == 1)
            assertTrue("auto-repeat while held: ${held.size}", held.size > 8)
            f.phoneRemote.keyUp(RemoteKeyCode.ok)
            until(what = "up") { f.remoteEnv.keys.lastOrNull()?.down == false }
            val n = f.remoteEnv.keys.size
            advance(f, 3_000L)
            assertEquals("nothing fires after release", n, f.remoteEnv.keys.size)
        } finally { f.close() }
    }

    @Test
    fun link_loss_mid_hold_releases_the_key_and_reconnect_replays_nothing() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            f.phoneRemote.keyDown(RemoteKeyCode.right)
            until(what = "down") { f.remoteEnv.keys.isNotEmpty() }
            advance(f, 900L)
            f.takeLinkDown()
            until(what = "TV released the held key") { f.remoteEnv.keys.lastOrNull()?.down == false }
            until(what = "phone released locally") { f.phoneRemote.state.value.heldKey == null }
            f.phoneRemote.tap(RemoteKeyCode.up) // while the link is down: dropped, never queued
            val before = f.remoteEnv.keys.size
            f.restoreLink()
            advance(f, 5_000L)
            assertEquals("no key fires after reconnect", before, f.remoteEnv.keys.size)
            // The fresh session works again.
            f.phoneRemote.tap(RemoteKeyCode.left)
            until(what = "fresh session key") { f.remoteEnv.keys.size == before + 2 }
            assertEquals(listOf("Dleft0", "Uleft0"), f.remoteEnv.keys.toList().takeLast(2).compact())
        } finally { f.close() }
    }

    @Test
    fun cloudstream_not_in_front_is_reported_and_keys_have_no_target() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            until(what = "status") { f.phoneRemote.state.value.supported }
            assertTrue(f.phoneRemote.state.value.front)
            f.remoteEnv.isFront = false
            advance(f, 600L)
            until(what = "front=false") { !f.phoneRemote.state.value.front }
            f.phoneRemote.tap(RemoteKeyCode.ok)
            delay(100)
            assertTrue(f.remoteEnv.keys.isEmpty())
        } finally { f.close() }
    }

    @Test
    fun typing_is_debounced_latest_wins_and_submit_flushes_then_submits() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            val edit = SimEdit(text = "ab")
            f.remoteEnv.edit = edit
            advance(f, 400L)
            until(what = "edit status") { f.phoneRemote.state.value.edit != null }
            assertEquals("ab", f.phoneRemote.state.value.text) // current TV text shown

            for (t in listOf("n", "ne", "new", "newe", "newer")) f.phoneRemote.setText(t) // fast burst
            advance(f, 400L)
            until(what = "applied") { edit.applied.isNotEmpty() }
            assertEquals("only the latest of the burst is sent", listOf("newer"), edit.applied.toList())
            assertTrue("TV keyboard is not popped over the results", edit.keyboardHides.get() >= 1)

            f.phoneRemote.setText("newer!")
            f.phoneRemote.submit() // before the debounce fires: text is flushed first
            until(what = "submitted") { edit.submits.get() == 1L }
            assertEquals("newer!", edit.text)
        } finally { f.close() }
    }

    @Test
    fun password_text_is_never_echoed_logged_or_sent_back() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            val edit = SimEdit(password = true, action = "done", hint = "Password", text = "tv-side-secret")
            f.remoteEnv.edit = edit
            advance(f, 400L)
            until(what = "edit status") { f.phoneRemote.state.value.edit != null }
            val shown = f.phoneRemote.state.value
            assertTrue(shown.edit!!.password)
            assertNull("the TV never sends password text", shown.edit!!.text)
            assertEquals("", shown.text)

            f.phoneRemote.setText("hunter2-typed")
            advance(f, 400L)
            until(what = "applied") { edit.applied.isNotEmpty() }
            advance(f, 1_000L) // let status polls run again
            assertEquals("", f.phoneRemote.state.value.text.takeIf { it != "hunter2-typed" } ?: "")
            assertNull(f.phoneRemote.state.value.edit!!.text)
            val logs = f.logMessages.joinToString("\n")
            assertFalse(logs.contains("hunter2"))
            assertFalse(logs.contains("tv-side-secret"))
        } finally { f.close() }
    }

    @Test
    fun field_change_drops_stale_text_for_the_old_field() = runBlocking<Unit> {
        val f = TvLinkSimulationFixture(folder.newFolder()).also { pump = it::pumpMainQueue }
        try {
            f.start()
            val first = SimEdit(); f.remoteEnv.edit = first
            advance(f, 400L)
            until(what = "first") { f.phoneRemote.state.value.edit != null }
            val oldGen = f.phoneRemote.state.value.edit!!.gen
            val second = SimEdit(hint = "Other"); f.remoteEnv.edit = second
            advance(f, 400L)
            until(what = "gen changed") { f.phoneRemote.state.value.edit?.gen != oldGen }
            f.phoneRemote.setText("x")
            advance(f, 400L)
            until(what = "applied to the new field") { second.applied.isNotEmpty() }
            assertTrue(first.applied.isEmpty())
            assertNotEquals(oldGen, f.phoneRemote.state.value.edit!!.gen)
        } finally { f.close() }
    }
}
