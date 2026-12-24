package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.RemoteKey
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyPhase

/** One synthesized key event for the TV. [longPress] is set only on the first repeat. */
data class RemoteKeySpec(
    val down: Boolean,
    val key: RemoteKeyCode,
    val repeatCount: Int,
    val longPress: Boolean,
)

fun interface RemoteKeySink { fun emit(spec: RemoteKeySpec) }

fun interface RemoteTimerHandle { fun cancel() }

/** Virtual-clock friendly timer seam. */
interface RemoteTimers {
    fun nowMs(): Long
    fun schedule(delayMs: Long, action: () -> Unit): RemoteTimerHandle
}

/**
 * TV-side key state machine for one authenticated session. Behaves like a physical remote:
 * DOWN, then (after the long-press timeout) repeats with the long-press flag on the first one,
 * then UP. Frames must arrive in strictly increasing [RemoteKey.ks]; stale or duplicate frames,
 * and frames beyond the rate bound, are dropped. A held key is released when heartbeats stop or the
 * session ends. Nothing is ever queued: after [release] only fresh frames act.
 */
class RemoteKeyEngine(
    private val timers: RemoteTimers,
    private val sink: RemoteKeySink,
    private val longPressMs: Long = 500L,
    private val repeatMs: Long = 100L,
    private val holdTimeoutMs: Long = 1_200L,
    private val burst: Int = 30,
    private val refillPerSecond: Int = 40,
) {
    private val lock = Any()
    private var lastKs = -1L
    private var held: RemoteKeyCode? = null
    private var repeat = 0
    private var lastFrameAt = 0L
    private var timer: RemoteTimerHandle? = null
    private var tokens = burst.toDouble()
    private var tokensAt = -1L
    private var closed = false

    /** True when the frame was accepted and acted on. */
    fun onFrame(frame: RemoteKey): Boolean = synchronized(lock) {
        if (closed) return false
        if (frame.ks <= lastKs) return false // stale, duplicate or out of order
        lastKs = frame.ks
        val now = timers.nowMs()
        // Release must always get through; everything else is rate bounded.
        if (frame.phase != RemoteKeyPhase.up && !takeToken(now)) return false
        when (frame.phase) {
            RemoteKeyPhase.down -> {
                if (held != null && held != frame.key) releaseLocked()
                if (held == frame.key) {
                    lastFrameAt = now
                } else {
                    held = frame.key
                    repeat = 0
                    lastFrameAt = now
                    sink.emit(RemoteKeySpec(true, frame.key, 0, false))
                    if (repeats(frame.key)) schedule(longPressMs)
                }
                true
            }
            RemoteKeyPhase.hold -> {
                if (held == frame.key) { lastFrameAt = now; true } else false
            }
            RemoteKeyPhase.up -> {
                if (held == frame.key) { releaseLocked(); true } else false
            }
        }
    }

    /** Session ended, fenced or link lost: release any held key; later frames are ignored. */
    fun release() = synchronized(lock) { releaseLocked() }

    fun close() = synchronized(lock) {
        closed = true
        releaseLocked()
    }

    private fun repeats(key: RemoteKeyCode) = when (key) {
        RemoteKeyCode.up, RemoteKeyCode.down, RemoteKeyCode.left, RemoteKeyCode.right, RemoteKeyCode.ok,
        RemoteKeyCode.volumeUp, RemoteKeyCode.volumeDown -> true
        else -> false
    }

    private fun schedule(delayMs: Long) {
        timer = timers.schedule(delayMs) { onTimer() }
    }

    private fun onTimer() = synchronized(lock) {
        val key = held ?: return@synchronized
        if (closed) return@synchronized
        if (timers.nowMs() - lastFrameAt > holdTimeoutMs) { // heartbeats stopped
            releaseLocked()
            return@synchronized
        }
        repeat++
        sink.emit(RemoteKeySpec(true, key, repeat, longPress = repeat == 1))
        schedule(repeatMs)
    }

    private fun releaseLocked() {
        timer?.cancel()
        timer = null
        val key = held ?: return
        held = null
        repeat = 0
        sink.emit(RemoteKeySpec(false, key, 0, false))
    }

    private fun takeToken(now: Long): Boolean {
        if (tokensAt < 0L) tokensAt = now
        tokens = minOf(burst.toDouble(), tokens + (now - tokensAt) * refillPerSecond / 1000.0)
        tokensAt = now
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}
