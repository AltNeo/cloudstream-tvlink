package com.lagradost.cloudstream3.tvlink.lockscreen

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneState
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LockscreenControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun tearDown() = scope.cancel()

    private class Rig(scope: CoroutineScope, val startResult: () -> Boolean = { true }, val askResult: () -> Boolean = { true }) {
        @Volatile var clock = 0L
        val view = MutableStateFlow(PlayerRemoteView())
        val phone = MutableStateFlow(TvLinkPhoneState(TvLinkPhoneStatus.READY, "tv"))
        val holds = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        @Volatile var starts = 0
        @Volatile var stops = 0
        @Volatile var asks = 0
        val controller = LockscreenController(
            scope = scope, view = view, phone = phone, nowMs = { clock },
            setHold = { holds += it },
            startService = { starts++; startResult() },
            stopService = { stops++ },
            askNotificationPermission = { asks++; askResult() },
            recheckMs = 20L,
        ).also { it.start() }
    }

    private val playing = PlayerRemoteView(visible = true, active = true, playerGen = "g", playing = true)

    @Test fun tv_player_start_holds_link_starts_service_asks_once_and_close_releases() {
        val r = Rig(scope)
        r.view.value = playing
        r.view.value = playing.copy(positionMs = 10)
        assertEquals(listOf(true), r.holds.toList()); assertEquals(1, r.starts); assertEquals(1, r.asks)
        r.view.value = PlayerRemoteView()
        assertEquals("kept through the TV-closed gap", listOf(true), r.holds.toList())
        assertEquals(0, r.stops)
        assertEquals(true, r.controller.model.value.waiting)
        r.clock = 91_000L
        val deadline = System.currentTimeMillis() + 2_000
        while (r.stops == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(listOf(true, false), r.holds.toList()); assertEquals(1, r.stops)
    }

    @Test fun refused_start_never_crashes_and_is_retried_on_next_state() {
        var ok = false
        val r = Rig(scope, startResult = { ok })
        r.view.value = playing
        assertEquals(1, r.starts); assertEquals(0, r.asks)
        ok = true
        r.view.value = playing.copy(positionMs = 5)
        assertEquals(2, r.starts); assertEquals(1, r.asks)
    }

    @Test fun dismiss_stops_service_and_does_not_restart_same_player() {
        val r = Rig(scope)
        r.view.value = playing
        r.controller.onDismissed()
        assertEquals(1, r.stops); assertFalse(r.holds.last())
        r.view.value = playing.copy(positionMs = 9)
        assertEquals(1, r.starts)
    }

    @Test fun link_gone_over_five_minutes_stops_via_recheck_timer() {
        val r = Rig(scope)
        r.view.value = playing
        r.phone.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, "tv")
        Thread.sleep(80)
        assertEquals(0, r.stops)
        r.clock = 5 * 60_000L + 1
        val deadline = System.currentTimeMillis() + 2_000
        while (r.stops == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, r.stops); assertFalse(r.holds.last())
    }

    @Test fun send_then_lock_starts_service_at_once_shows_starting_and_live_player_takes_over() {
        val r = Rig(scope)
        r.controller.onSending("Living Room TV")
        assertEquals(1, r.starts); assertEquals(listOf(true), r.holds.toList())
        assertEquals("Living Room TV", r.controller.model.value.starting)
        assertEquals(true, r.controller.model.value.waiting)
        r.view.value = playing
        assertEquals(null, r.controller.model.value.starting)
        assertEquals(false, r.controller.model.value.waiting)
        assertEquals(1, r.starts)
    }

    @Test fun failed_or_declined_send_ends_the_starting_service() {
        val r = Rig(scope)
        r.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Sending("TV"))
        assertEquals(1, r.starts)
        r.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Declined)
        assertEquals(1, r.stops); assertFalse(r.holds.last())
        val r2 = Rig(scope)
        r2.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Sending("TV"))
        r2.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Playing("TV"))
        assertEquals(0, r2.stops) // still bridging until the live player arrives
    }

    @Test fun starting_is_bounded_by_the_three_minute_window() {
        val r = Rig(scope)
        r.controller.onSending("TV")
        r.clock = 3 * 60_000L + 1
        val deadline = System.currentTimeMillis() + 2_000
        while (r.stops == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, r.stops); assertFalse(r.holds.last())
    }

    @Test fun permission_marked_asked_only_when_dialog_was_really_requested() {
        var ok = false
        val r = Rig(scope, askResult = { ok })
        r.view.value = playing
        r.view.value = playing.copy(positionMs = 1)
        assertEquals(2, r.asks) // not settled: tried again on the next state
        ok = true
        r.view.value = playing.copy(positionMs = 2)
        r.view.value = playing.copy(positionMs = 3)
        assertEquals(3, r.asks) // settled: never again
    }

    @Test fun permission_is_asked_when_the_player_goes_live_not_at_the_tap() {
        val r = Rig(scope)
        r.controller.onFinding("TV")
        r.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Sending("TV"))
        assertEquals(0, r.asks)
        r.view.value = playing
        assertEquals(1, r.asks)
    }

    @Test fun finding_links_starts_service_at_the_tap_and_text_flips_when_links_found() {
        val r = Rig(scope)
        r.controller.onFinding("Living Room TV")
        assertEquals(1, r.starts); assertEquals(listOf(true), r.holds.toList())
        assertEquals(true, r.controller.model.value.finding)
        r.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Sending("Living Room TV"))
        assertEquals(false, r.controller.model.value.finding)
        assertEquals("Living Room TV", r.controller.model.value.starting)
        assertEquals(1, r.starts)
    }

    @Test fun finding_ends_on_no_links_cancel_and_after_three_minutes() {
        val r = Rig(scope)
        r.controller.onFinding("TV")
        r.controller.onHandoffStatus(com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.CantPlay(
            "TV", com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure.NO_LINKS))
        assertEquals(1, r.stops)
        val r2 = Rig(scope)
        r2.controller.onFinding("TV"); r2.controller.onSendEnded()
        assertEquals(1, r2.stops)
        val r3 = Rig(scope)
        r3.controller.onFinding("TV")
        r3.clock = 3 * 60_000L + 1
        val deadline = System.currentTimeMillis() + 2_000
        while (r3.stops == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, r3.stops)
    }
}
