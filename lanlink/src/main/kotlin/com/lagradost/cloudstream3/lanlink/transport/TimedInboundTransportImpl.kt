package com.lagradost.cloudstream3.lanlink.transport

import kotlin.concurrent.withLock

private const val HANDSHAKE_TIMEOUT_NANOS = 5_000_000_000L
private const val IDLE_TIMEOUT_NANOS = 45_000_000_000L

internal fun createTimedInboundTransport(
    source: TimedFrameSource,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TimedInboundTransport = TimedInboundTransportImpl(source, scheduler, startedAtNanos)

private class TimedInboundTransportImpl(
    private val timedSource: TimedFrameSource,
    private val scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
) : InboundTransportCore(timedSource), TimedInboundTransport {
    private val handshakeDeadlineNanos = startedAtNanos + HANDSHAKE_TIMEOUT_NANOS

    private var handshakeCompleted = false
    private var activeDeadlineNanos = handshakeDeadlineNanos
    private var timerGeneration = 0L
    private var currentAlarm: TransportAlarm? = null

    init {
        if (scheduler.nowNanos() >= handshakeDeadlineNanos) {
            finish(InboundEnd.HANDSHAKE_TIMEOUT)
        } else {
            try {
                timedSource.enableKeepAlive()
            } catch (e: Exception) {
                finish(InboundEnd.SOCKET_ERROR)
            }
            if (!isTerminal()) {
                if (scheduler.nowNanos() >= handshakeDeadlineNanos) {
                    finish(InboundEnd.HANDSHAKE_TIMEOUT)
                } else {
                    val gen = lock.withLock {
                        timerGeneration += 1
                        timerGeneration
                    }
                    armAlarm(gen, handshakeDeadlineNanos)
                }
            }
        }
    }

    override fun completeHandshake() {
        var expire: InboundEnd? = null
        var first = false
        var arm = false
        var armGen = 0L
        var armDeadline = 0L
        var oldAlarm: TransportAlarm? = null
        lock.withLock {
            if (isTerminal() || handshakeCompleted) return
            val now = scheduler.nowNanos()
            if (now >= handshakeDeadlineNanos) {
                val reason = InboundEnd.HANDSHAKE_TIMEOUT
                first = markTerminalLocked(reason)
                expire = reason
            } else {
                handshakeCompleted = true
                val deadline = now + IDLE_TIMEOUT_NANOS
                activeDeadlineNanos = deadline
                timerGeneration += 1
                armGen = timerGeneration
                armDeadline = deadline
                arm = true
                oldAlarm = currentAlarm
                currentAlarm = null
            }
        }
        if (expire != null) {
            completeTerminal(expire, first)
            return
        }
        if (arm) {
            oldAlarm?.cancel()
            armAlarm(armGen, armDeadline)
        }
    }

    override fun beforeEnqueue(frame: ByteArray): InboundEnd? {
        var expire: InboundEnd? = null
        var first = false
        var arm = false
        var armGen = 0L
        var armDeadline = 0L
        var oldAlarm: TransportAlarm? = null
        lock.withLock {
            if (isTerminal()) return null
            val now = scheduler.nowNanos()
            if (now >= activeDeadlineNanos) {
                val reason = if (handshakeCompleted) {
                    InboundEnd.IDLE_TIMEOUT
                } else {
                    InboundEnd.HANDSHAKE_TIMEOUT
                }
                first = markTerminalLocked(reason)
                expire = reason
            } else if (handshakeCompleted) {
                val deadline = now + IDLE_TIMEOUT_NANOS
                activeDeadlineNanos = deadline
                timerGeneration += 1
                armGen = timerGeneration
                armDeadline = deadline
                arm = true
                oldAlarm = currentAlarm
                currentAlarm = null
            }
        }
        if (expire != null) {
            return completeTerminal(expire, first)
        }
        if (arm) {
            oldAlarm?.cancel()
            armAlarm(armGen, armDeadline)
        }
        return null
    }

    override fun discardsQueue(reason: InboundEnd): Boolean =
        super.discardsQueue(reason) ||
            reason == InboundEnd.HANDSHAKE_TIMEOUT ||
            reason == InboundEnd.IDLE_TIMEOUT

    override fun onTerminal(reason: InboundEnd) {
        val alarm = lock.withLock {
            timerGeneration += 1
            val existing = currentAlarm
            currentAlarm = null
            existing
        }
        alarm?.cancel()
    }

    private fun armAlarm(generation: Long, deadline: Long) {
        val newAlarm = scheduler.scheduleAt(deadline) {
            onAlarm(generation, deadline)
        }
        var cancelNew = false
        lock.withLock {
            if (timerGeneration == generation && !isTerminal()) {
                currentAlarm = newAlarm
            } else {
                cancelNew = true
            }
        }
        if (cancelNew) newAlarm.cancel()
    }

    private fun onAlarm(generation: Long, deadline: Long) {
        var expire: InboundEnd? = null
        var first = false
        var rearm = false
        var rearmGen = 0L
        var oldAlarm: TransportAlarm? = null
        lock.withLock {
            if (generation != timerGeneration || isTerminal()) return
            if (deadline != activeDeadlineNanos) return
            val now = scheduler.nowNanos()
            if (now >= deadline) {
                val reason = if (handshakeCompleted) {
                    InboundEnd.IDLE_TIMEOUT
                } else {
                    InboundEnd.HANDSHAKE_TIMEOUT
                }
                first = markTerminalLocked(reason)
                expire = reason
            } else {
                timerGeneration += 1
                rearmGen = timerGeneration
                rearm = true
                oldAlarm = currentAlarm
                currentAlarm = null
            }
        }
        if (expire != null) {
            completeTerminal(expire, first)
        } else if (rearm) {
            oldAlarm?.cancel()
            armAlarm(rearmGen, deadline)
        }
    }
}
