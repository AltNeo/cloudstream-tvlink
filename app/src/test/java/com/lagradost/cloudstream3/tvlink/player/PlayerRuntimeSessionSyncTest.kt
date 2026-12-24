package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRuntimeSessionSyncTest {
    private fun target(session: PlayerRemoteSession) = TvLinkPhoneTarget(
        peerId = session.peerId,
        displayName = session.tvName,
        sessionToken = session.sessionToken,
        sessionGeneration = session.sessionGeneration,
    )

    private fun snapshot(gen: String, seq: Long) = PlayerSnapshot(
        playerGen = gen,
        seq = seq,
        active = true,
        playing = true,
        positionMs = 1_000L,
        durationMs = 300_000L,
        title = "The Salt Line",
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
    )

    @Test
    fun delayed_old_null_or_old_snapshot_cannot_clear_newer_session() {
        val first = PlayerRemoteSession("tv-1", "token-1", 1L, "Living Room TV")
        val second = PlayerRemoteSession("tv-1", "token-2", 2L, "Living Room TV")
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
        var currentTargets = listOf<TvLinkPhoneTarget>()
        val sync = PlayerRuntimeSessionSync(coordinator) { currentTargets }

        currentTargets = listOf(target(first))
        sync.onTargetsEmitted(listOf(target(first)))
        sync.onSnapshot(target(first), snapshot("gen-1", 1L))
        currentTargets = listOf(target(second))
        sync.onTargetsEmitted(listOf(target(second)))

        // A delayed emission captured from the old empty/old-target read must re-read
        // runtime.targets.value (already the replacement session) and not disconnect it.
        sync.onTargetsEmitted(emptyList())
        sync.onTargetsEmitted(listOf(target(first)))
        sync.onSnapshot(target(first), snapshot("gen-1", 2L))
        assertEquals(second, coordinator.currentSession())
        assertTrue(events.contains("connect:token-2"))
        assertTrue("disconnect:token-2" !in events)

        sync.onSnapshot(target(second), snapshot("gen-2", 1L))
        currentTargets = emptyList()
        sync.onTargetsEmitted(emptyList())
        assertEquals(null, coordinator.currentSession())
        assertTrue(events.last() == "disconnect:token-2")
        assertEquals(
            listOf(
                "connect:token-1",
                "snapshot:token-1:gen-1:1",
                "disconnect:token-1",
                "connect:token-2",
                "snapshot:token-2:gen-2:1",
                "disconnect:token-2",
            ),
            events,
        )
    }
}
