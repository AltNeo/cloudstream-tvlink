package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverStartSupervisorTest {
    private var now = 0L
    private val timers = mutableListOf<Timer>()
    private val logs = mutableListOf<String>()
    private var resumed = true
    private var attached = false
    private val outcomes = ArrayDeque<() -> ReceiverStartOutcome>()
    private var starts = 0
    private val supervisor = ReceiverStartSupervisor(
        hostReady = { resumed },
        isAttached = { attached },
        tryStart = {
            starts++
            (outcomes.removeFirstOrNull() ?: { ReceiverStartOutcome.STARTED })()
        },
        timer = StartTimer { delay, action ->
            val t = Timer(now + delay, action)
            timers += t
            return@StartTimer { t.cancelled = true }
        },
        log = { logs += it },
    )

    private class Timer(val at: Long, val action: () -> Unit) {
        var cancelled = false
    }

    private fun advance(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += 50
            while (true) {
                val due = timers.firstOrNull { !it.cancelled && it.at <= now } ?: break
                timers.remove(due)
                due.action()
            }
        }
    }

    @Test
    fun resumed_host_starts_once_and_attach_stops_retries() {
        supervisor.request()
        assertEquals(1, starts)
        attached = true
        advance(10_000)
        assertEquals(1, starts)
        supervisor.ensure()
        supervisor.ensure()
        assertEquals(1, starts)
    }

    @Test
    fun not_resumed_defers_until_resume() {
        resumed = false
        supervisor.request()
        assertEquals(0, starts)
        advance(20_000)
        assertEquals(0, starts)
        resumed = true
        supervisor.ensure()
        assertEquals(1, starts)
    }

    @Test
    fun null_and_throwing_start_retry_then_succeed() {
        outcomes += { ReceiverStartOutcome.NULL_SERVICE }
        outcomes += { throw IllegalStateException("denied") }
        supervisor.request()
        assertEquals(1, starts)
        advance(500)
        assertEquals(2, starts)
        advance(1_000)
        assertEquals(3, starts)
        attached = true
        advance(10_000)
        assertEquals(3, starts)
        assertTrue(logs.any { it.startsWith("result=throw type=IllegalStateException") })
        assertTrue(logs.any { it.startsWith("result=null_service") })
    }

    @Test
    fun start_that_never_attaches_is_bounded_and_new_resume_gets_fresh_budget() {
        supervisor.request()
        advance(60_000)
        assertEquals(ReceiverStartSupervisor.MAX_ATTEMPTS, starts)
        assertTrue(logs.any { it.startsWith("gave-up") })
        advance(60_000)
        assertEquals(ReceiverStartSupervisor.MAX_ATTEMPTS, starts)
        supervisor.ensure() // later foreground event
        assertEquals(ReceiverStartSupervisor.MAX_ATTEMPTS + 1, starts)
    }

    @Test
    fun cancel_stops_pending_retry_and_blocks_ensure() {
        outcomes += { ReceiverStartOutcome.NOT_READY }
        supervisor.request()
        supervisor.cancel("fence")
        advance(60_000)
        assertEquals(1, starts)
        supervisor.ensure()
        assertEquals(1, starts)
    }

    @Test
    fun host_leaving_foreground_pauses_retry() {
        outcomes += { ReceiverStartOutcome.FAILED }
        supervisor.request()
        resumed = false
        advance(5_000)
        assertEquals(1, starts)
        resumed = true
        supervisor.ensure()
        assertEquals(2, starts)
    }

    @Test
    fun no_duplicate_start_while_attempt_pending() {
        supervisor.request()
        supervisor.ensure()
        supervisor.request()
        assertEquals(1, starts) // a pending attempt is never duplicated
        assertFalse(timers.count { !it.cancelled } > 1)
    }

    @Test
    fun logs_contain_no_identifying_data() {
        supervisor.request()
        supervisor.cancel("stop")
        assertTrue(logs.all { Regex("^[a-z0-9_= -]+$|^result=throw type=\\w+$").matches(it) })
    }
}
