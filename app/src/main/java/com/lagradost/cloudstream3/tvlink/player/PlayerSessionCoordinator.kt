package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import java.util.ArrayDeque

/**
 * Single serialized delivery point for phone player session/snapshot events. Both runtime
 * collectors feed here so connected/disconnected/snapshot callbacks cannot reorder, and late
 * targets/snapshots from an older exact session cannot replace the current one. Observer
 * callbacks are queued under the lock and delivered outside it by one serialized drainer.
 */
internal class PlayerSessionCoordinator(
    private val observer: PhonePlayerObserver?,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var current: PlayerRemoteSession? = null
    private val pending = ArrayDeque<() -> Unit>()
    private var delivering = false

    fun onLiveTarget(next: PlayerRemoteSession?) {
        synchronized(lock) {
            val previous = current
            if (next != null && previous != null &&
                previous.peerId == next.peerId &&
                next.sessionGeneration < previous.sessionGeneration
            ) {
                return
            }
            if (previous != null && (next == null || !previous.sameSession(next))) {
                pending.addLast { observer?.onSessionDisconnected(previous) }
            }
            if (next != null && (previous == null || !previous.sameSession(next))) {
                pending.addLast { observer?.onSessionConnected(next) }
            }
            current = next
        }
        drain()
    }

    fun onSnapshot(target: PlayerRemoteSession, snapshot: PlayerSnapshot) {
        synchronized(lock) {
            val live = current ?: return
            if (!live.sameSession(target)) return
            pending.addLast { observer?.onSnapshot(target, snapshot) }
        }
        drain()
    }

    fun currentSession(): PlayerRemoteSession? = synchronized(lock) { current }

    private fun drain() {
        while (true) {
            val event = synchronized(lock) {
                if (delivering) return
                val next = pending.pollFirst() ?: return
                delivering = true
                next
            }
            try {
                event()
            } catch (_: Throwable) {
                log("player-session observer=failed")
            }
            synchronized(lock) { delivering = false }
        }
    }
}
