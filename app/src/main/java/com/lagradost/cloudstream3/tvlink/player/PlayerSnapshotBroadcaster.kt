package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal fun interface PlayerSnapshotSink {
    fun send(snapshot: PlayerSnapshot): Boolean
}

/**
 * Fan-out sender for TV snapshots. Every live session drains independently off the caller thread,
 * coalescing to the latest snapshot; a slow socket never blocks another session or the main thread.
 */
internal class PlayerSnapshotBroadcaster(
    private val executor: Executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tvlink-player-snapshot").apply { isDaemon = true }
    },
    private val log: (String) -> Unit = {},
) {
    private class Sender(val sink: PlayerSnapshotSink) {
        val lock = Any()
        var latest: PlayerSnapshot? = null
        var running = false
        var closed = false
    }

    private val lock = Any()
    private val senders = IdentityHashMap<Any, Sender>()

    fun register(key: Any, sink: PlayerSnapshotSink) {
        val replaced: Sender?
        synchronized(lock) {
            replaced = senders.put(key, Sender(sink))
        }
        replaced?.let(::closeSender)
    }

    fun unregister(key: Any) {
        val removed = synchronized(lock) { senders.remove(key) }
        removed?.let(::closeSender)
    }

    fun hasTargets(): Boolean = synchronized(lock) { senders.isNotEmpty() }

    fun publish(snapshot: PlayerSnapshot) {
        val targets = synchronized(lock) { senders.values.toList() }
        targets.forEach { offer(it, snapshot) }
    }

    fun close() {
        val all = synchronized(lock) {
            val copy = senders.values.toList()
            senders.clear()
            copy
        }
        all.forEach(::closeSender)
    }

    private fun closeSender(sender: Sender) {
        synchronized(sender.lock) {
            sender.closed = true
            sender.latest = null
        }
    }

    private fun offer(sender: Sender, snapshot: PlayerSnapshot) {
        val schedule = synchronized(sender.lock) {
            if (sender.closed) return
            sender.latest = snapshot
            if (sender.running) {
                false
            } else {
                sender.running = true
                true
            }
        }
        if (!schedule) return
        try {
            executor.execute { drain(sender) }
        } catch (_: Throwable) {
            log("player-snapshot schedule=failed")
            synchronized(sender.lock) {
                sender.running = false
                sender.latest = null
            }
        }
    }

    private fun drain(sender: Sender) {
        while (true) {
            val next = synchronized(sender.lock) {
                val candidate = sender.latest
                sender.latest = null
                if (candidate == null || sender.closed) {
                    sender.running = false
                    return
                }
                candidate
            }
            val ok = try {
                sender.sink.send(next)
            } catch (_: Throwable) {
                false
            }
            if (!ok) log("player-snapshot send=failed")
        }
    }
}
