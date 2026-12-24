package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler

internal const val TV_LINK_KEEPALIVE_INTERVAL_NANOS = 15_000_000_000L

/**
 * Sends a tiny application KeepAlive frame every [intervalNanos] on the armed session transport
 * so the peer's 45 s inbound deadline re-arms. The receiver ignores the unknown wire type; stops
 * on close or send failure and owns exactly one scheduler alarm.
 */
internal class TvLinkSessionKeepAlive(
    private val scheduler: TransportDeadlineScheduler,
    private val intervalNanos: Long = TV_LINK_KEEPALIVE_INTERVAL_NANOS,
    private val send: () -> Boolean,
) : AutoCloseable {
    private val lock = Any()
    private var active = false
    private var alarm: TransportAlarm? = null

    fun start() {
        synchronized(lock) {
            if (active) return
            active = true
            scheduleLocked()
        }
    }

    private fun scheduleLocked() {
        val deadline = scheduler.nowNanos() + intervalNanos
        alarm = try {
            scheduler.scheduleAt(deadline) { onAlarm() }
        } catch (_: Throwable) {
            active = false
            null
        }
    }

    private fun onAlarm() {
        val shouldSend = synchronized(lock) {
            if (!active) {
                false
            } else {
                alarm = null
                true
            }
        }
        if (!shouldSend) return
        val sent = try {
            send()
        } catch (_: Throwable) {
            false
        }
        if (!sent) {
            close()
            return
        }
        synchronized(lock) {
            if (active && alarm == null) scheduleLocked()
        }
    }

    override fun close() {
        val toCancel = synchronized(lock) {
            if (!active) {
                null
            } else {
                active = false
                alarm.also { alarm = null }
            }
        }
        try {
            toCancel?.cancel()
        } catch (_: Throwable) {
        }
    }
}
