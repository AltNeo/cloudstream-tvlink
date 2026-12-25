package com.lagradost.cloudstream3.tvlink.remote

import com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec
import com.lagradost.cloudstream3.lanlink.remote.RemoteTimerHandle
import com.lagradost.cloudstream3.lanlink.remote.RemoteTimers
import com.lagradost.cloudstream3.lanlink.wire.RemoteKey
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyPhase
import com.lagradost.cloudstream3.lanlink.wire.RemoteStatus
import com.lagradost.cloudstream3.lanlink.wire.RemoteSubmit
import com.lagradost.cloudstream3.lanlink.wire.RemoteText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TV-side core with hand-driven timers and a deferred UI queue (so liveness is re-checked on "main"). */
class TvRemoteCoreTest {
    private class Env : TvRemoteEnv {
        var edit: TvEditField? = null
        val keys = ArrayList<RemoteKeySpec>()
        val queue = ArrayList<() -> Unit>()
        override fun front() = true
        override fun volumeSupported() = true
        override fun focusedEdit() = edit
        override fun dispatch(spec: RemoteKeySpec): Boolean { keys += spec; return true }
        override fun post(action: () -> Unit) { queue += action }
        fun drain() { while (queue.isNotEmpty()) queue.removeAt(0)() }
    }

    private class Field : TvEditField {
        override val identity: Any get() = this
        override val password = false
        override val multiline = false
        override val action = "search"
        override val hint: String? = null
        override var text = ""
        val applied = ArrayList<String>()
        var submits = 0
        override fun replaceText(text: String) { this.text = text; applied += text }
        override fun submit() { submits++ }
        override fun hideKeyboard() {}
    }

    private val clock = object : RemoteTimers {
        var now = 0L
        override fun nowMs() = now
        override fun schedule(delayMs: Long, action: () -> Unit) = RemoteTimerHandle { }
    }

    private class Fixture(clock: RemoteTimers) {
        val env = Env()
        val field = Field()
        val statuses = ArrayList<RemoteStatus>()
        var live = true
        val core = TvRemoteCore<String>(env, clock, { _ -> { s -> statuses += s; true } }, live = { live })
        fun open(): RemoteEdit1 {
            env.edit = field
            core.onSessionOpened("s")
            env.drain()
            return RemoteEdit1(statuses.last().edit!!.gen)
        }
    }
    private data class RemoteEdit1(val gen: Long)

    @Test fun key_down_needs_a_live_session_on_the_ui_thread_but_release_always_goes() {
        val f = Fixture(clock)
        f.open()
        f.core.onPayload("s", RemoteKey(1, RemoteKeyCode.right, RemoteKeyPhase.down))
        f.live = false // link dies between receipt and the UI-thread run
        f.env.drain()
        assertTrue("no key press for a dead session", f.env.keys.none { it.down })
        f.live = true
        f.core.onPayload("s", RemoteKey(2, RemoteKeyCode.right, RemoteKeyPhase.up))
        f.core.onPayload("s", RemoteKey(3, RemoteKeyCode.right, RemoteKeyPhase.down))
        f.env.drain()
        f.env.keys.removeAll { !it.down }
        assertEquals(1, f.env.keys.count { it.down })
        f.live = false
        f.core.onPayload("s", RemoteKey(4, RemoteKeyCode.right, RemoteKeyPhase.up))
        f.env.drain()
        assertEquals("release still goes out", 1, f.env.keys.count { !it.down })
    }

    @Test fun text_and_submit_are_dropped_when_the_session_closed_or_died_before_the_ui_run() {
        val f = Fixture(clock)
        val gen = f.open().gen
        f.core.onPayload("s", RemoteText(gen, 1, "a"))
        f.core.onSessionClosed("s")
        f.env.drain()
        assertTrue(f.field.applied.isEmpty())
        f.core.onSessionOpened("s")
        f.env.drain()
        val gen2 = f.statuses.last().edit!!.gen
        f.core.onPayload("s", RemoteText(gen2, 1, "b"))
        f.core.onPayload("s", RemoteSubmit(gen2, 2))
        f.live = false
        f.env.drain()
        assertTrue(f.field.applied.isEmpty())
        assertEquals(0, f.field.submits)
    }

    @Test fun text_gen_is_per_session_and_never_reused_across_sessions() {
        val f = Fixture(clock)
        val first = f.open().gen
        f.core.onSessionClosed("s")
        f.core.onSessionOpened("s")
        f.env.drain()
        val second = f.statuses.last().edit!!.gen
        assertTrue("a new session never reuses a field generation", second > first)
        f.core.onPayload("s", RemoteText(first, 1, "old"))
        f.env.drain()
        assertTrue(f.field.applied.isEmpty())
        f.core.onPayload("s", RemoteText(999, 2, "unreported"))
        f.env.drain()
        assertTrue("a gen this session was never told is stale", f.field.applied.isEmpty())
        f.core.onPayload("s", RemoteText(second, 3, "ok"))
        f.env.drain()
        assertEquals(listOf("ok"), f.field.applied)
    }

    @Test fun text_and_submit_share_a_rate_bound() {
        val f = Fixture(clock)
        val gen = f.open().gen
        for (i in 1..60L) f.core.onPayload("s", RemoteText(gen, i, "t$i"))
        for (i in 61..90L) f.core.onPayload("s", RemoteSubmit(gen, i))
        f.env.drain()
        val total = f.field.applied.size + f.field.submits
        assertTrue("bounded to the burst, was $total", total <= 12)
        clock.now += 1_000
        f.core.onPayload("s", RemoteText(gen, 100, "later"))
        f.env.drain()
        assertEquals("later", f.field.applied.last())
    }
}
