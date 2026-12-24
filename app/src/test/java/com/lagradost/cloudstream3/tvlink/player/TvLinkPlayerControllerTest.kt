package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerCommand
import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkPlayerControllerTest {
    private val session = PlayerRemoteSession("tv-1", "token-secret", 1L, "Living Room TV")

    private fun snapshot(seq: Long, playing: Boolean) = PlayerSnapshot(
        playerGen = "gen-1",
        seq = seq,
        active = true,
        playing = playing,
        positionMs = 10_000L,
        durationMs = 300_000L,
        title = "The Salt Line",
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
    )

    @Test
    fun latency_logs_three_phone_stages_and_only_truthful_matching_confirm() {
        var clock = 1_000L
        val logs = ArrayList<String>()
        var sent: OutgoingPlayerCommand? = null
        val controller = TvLinkPlayerController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            stateSink = MutableStateFlow(PlayerRemoteView()),
            nowMs = { clock },
            newId = { "cmd-secret-id" },
            sendCommand = { outgoing ->
                sent = outgoing
                true
            },
            log = { logs += it },
        )
        controller.onSessionConnected(session)
        controller.onSnapshot(session, snapshot(seq = 1L, playing = true))
        controller.send(PlayerAction.pause)
        assertNotNull(sent)
        assertTrue(logs.any {
            it.contains("player-latency stage=phone-send action=pause") &&
                it.contains("click_to_issued_ms=") &&
                it.contains("issued_to_write_ms=") &&
                it.contains("click_to_sent_ms=") &&
                it.contains("result=ok")
        })

        // Old pre-action snapshot with newer seq does not confirm.
        clock = 1_100L
        controller.onSnapshot(session, snapshot(seq = 2L, playing = true))
        assertFalse(logs.any { it.contains("stage=phone-confirm") })

        // Matching post-click snapshot confirms with bounded monotonic duration.
        clock = 1_200L
        controller.onSnapshot(session, snapshot(seq = 3L, playing = false))
        val confirm = logs.single { it.contains("stage=phone-confirm") }
        assertTrue(confirm.contains("action=pause"))
        assertTrue(confirm.contains("click_to_confirm_ms=200"))

        val allLogs = logs.joinToString("\n")
        assertFalse(allLogs.contains("cmd-secret-id"))
        assertFalse(allLogs.contains("token-secret"))
        assertFalse(allLogs.contains("The Salt Line"))
        assertFalse(allLogs.contains("Living Room TV"))
        assertEquals(1, logs.count { it.contains("stage=phone-send") })
    }

    @Test
    fun baseline_matched_slider_seek_logs_fixed_skip_and_no_success_confirm() {
        var clock = 1_000L
        val logs = ArrayList<String>()
        var sent: OutgoingPlayerCommand? = null
        val controller = TvLinkPlayerController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            stateSink = MutableStateFlow(PlayerRemoteView()),
            nowMs = { clock },
            newId = { "cmd-seek-near" },
            sendCommand = { outgoing ->
                sent = outgoing
                true
            },
            log = { logs += it },
        )
        controller.onSessionConnected(session)
        controller.onSnapshot(session, snapshot(seq = 1L, playing = false))
        controller.send(PlayerAction.seekTo, 10_500L)
        assertNotNull(sent)
        clock = 1_200L
        controller.onSnapshot(session, snapshot(seq = 2L, playing = false).copy(positionMs = 10_500L))

        assertTrue(logs.any { it.contains("stage=phone-send action=seekTo") })
        assertTrue(
            logs.any {
                it == "player-latency stage=phone-confirm-skipped action=seekTo reason=baseline_match"
            },
        )
        assertFalse(logs.any { it.contains("stage=phone-confirm ") })
        val allLogs = logs.joinToString("\n")
        listOf("cmd-seek-near", "token-secret", "The Salt Line", "Living Room TV").forEach { secret ->
            assertFalse(allLogs.contains(secret))
        }
    }

    @Test
    fun volume_command_is_sent_without_optimistic_level_and_uses_current_generation() {
        var sent: OutgoingPlayerVolumeCommand? = null
        val logs = ArrayList<String>()
        val controller = TvLinkPlayerController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            stateSink = MutableStateFlow(PlayerRemoteView()),
            nowMs = { 1_000L },
            newId = { "vol-secret-id" },
            sendCommand = { false },
            sendVolumeCommand = { outgoing ->
                sent = outgoing
                false
            },
            log = { logs += it },
        )
        controller.onSessionConnected(session)
        val snap = snapshot(seq = 1L, playing = false).copy(volume = PlayerVolume(2, 8, 15))
        controller.onSnapshot(session, snap)
        controller.setVolume(10)
        assertNotNull(sent)
        assertEquals(10, sent!!.command.level)
        assertEquals("gen-1", sent.command.playerGen)
        assertEquals(2, controller.state.value.volume?.min)
        assertEquals(8, controller.state.value.volume?.level)
        assertEquals(10, controller.state.value.pendingVolumeLevel)
        assertTrue(logs.any { it == "player-volume send=failed" })
        val all = logs.joinToString("\n")
        assertFalse(all.contains("vol-secret-id"))
        assertFalse(all.contains("token-secret"))
        assertFalse(all.contains("Living Room TV"))
    }

}
