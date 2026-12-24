package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSessionCoordinatorTest {
    private val first = PlayerRemoteSession("tv-1", "token-1", 1L, "Living Room TV")
    private val second = PlayerRemoteSession("tv-1", "token-2", 2L, "Living Room TV")
    private val otherTv = PlayerRemoteSession("tv-2", "token-1", 1L, "Bedroom TV")

    private fun snapshot(gen: String, seq: Long, title: String = "The Salt Line") = PlayerSnapshot(
        playerGen = gen,
        seq = seq,
        active = true,
        playing = true,
        positionMs = 1_000L,
        durationMs = 300_000L,
        title = title,
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
    )

    @Test
    fun late_old_target_and_snapshot_cannot_replace_new_session() {
        val events = ArrayList<String>()
        val observer = object : PhonePlayerObserver {
            override fun onSessionConnected(session: PlayerRemoteSession) {
                events += "connect:${session.sessionToken}"
            }
            override fun onSessionDisconnected(session: PlayerRemoteSession) {
                events += "disconnect:${session.sessionToken}"
            }
            override fun onSnapshot(target: PlayerRemoteSession, snapshot: PlayerSnapshot) {
                events += "snapshot:${target.sessionToken}:${snapshot.playerGen}:${snapshot.seq}"
            }
        }
        val coordinator = PlayerSessionCoordinator(observer)
        coordinator.onLiveTarget(first)
        coordinator.onSnapshot(first, snapshot("gen-1", 1L))
        coordinator.onLiveTarget(second)
        assertEquals(second, coordinator.currentSession())

        // A delayed old live-target or snapshot must never revert/overwrite the new session.
        coordinator.onLiveTarget(first)
        coordinator.onSnapshot(first, snapshot("gen-old", 9L, "Old Show"))
        coordinator.onSnapshot(second, snapshot("gen-2", 1L))
        assertEquals(second, coordinator.currentSession())
        assertEquals(
            listOf(
                "connect:token-1",
                "snapshot:token-1:gen-1:1",
                "disconnect:token-1",
                "connect:token-2",
                "snapshot:token-2:gen-2:1",
            ),
            events,
        )

        coordinator.onLiveTarget(null)
        coordinator.onSnapshot(second, snapshot("gen-2", 2L))
        assertEquals("disconnect:token-2", events.last())
    }

    @Test
    fun coordinator_delivers_old_snapshot_only_after_exact_session_reset_flow() {
        val stateFlow = MutableStateFlow(PlayerRemoteView())
        val controller = TvLinkPlayerController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            stateSink = stateFlow,
            nowMs = { 1_000L },
            newId = { "cmd-1" },
            sendCommand = { false },
        )
        val coordinator = PlayerSessionCoordinator(controller)
        coordinator.onLiveTarget(first)
        coordinator.onSnapshot(first, snapshot("gen-1", 1L, "First Show"))
        assertTrue(stateFlow.value.visible)
        assertEquals("gen-1", stateFlow.value.playerGen)

        coordinator.onLiveTarget(second)
        assertTrue(stateFlow.value.reconnecting)
        coordinator.onLiveTarget(first)
        coordinator.onSnapshot(first, snapshot("gen-1", 2L, "Old Show"))
        assertEquals("old snapshot must be ignored", "First Show", stateFlow.value.title)

        coordinator.onSnapshot(second, snapshot("gen-2", 1L, "Second Show"))
        assertFalse(stateFlow.value.reconnecting)
        assertEquals("Second Show", stateFlow.value.title)
        assertEquals("gen-2", stateFlow.value.playerGen)
        assertEquals(second, coordinator.currentSession())
        coordinator.onLiveTarget(otherTv)
        assertEquals(otherTv, coordinator.currentSession())
        assertNotNull(coordinator.currentSession())
    }
}
