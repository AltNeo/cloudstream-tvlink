package com.lagradost.cloudstream3.tvlink.lockscreen

import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import kotlin.math.abs

/**
 * Rapid volume-key presses step from a local pending target, not the last confirmed TV level, and
 * settle on the confirmed level after [settleMs]. All values are TV levels (min..max).
 */
internal class LockscreenVolumeTracker(
    private val settleMs: Long = 1_500L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var pending: Int? = null
    private var pendingAtMs = 0L

    /** Direction press: returns the TV level to send. */
    fun press(volume: PlayerVolume, direction: Int): Int {
        val base = activePending() ?: volume.level
        val target = (base + direction.coerceIn(-1, 1)).coerceIn(volume.min, volume.max)
        pending = target
        pendingAtMs = nowMs()
        return target
    }

    /** Absolute set from the session (slider-style); [sessionLevel] is 0..(max-min). */
    fun setTo(volume: PlayerVolume, sessionLevel: Int): Int {
        val target = LockscreenVolume.toTvLevel(volume, sessionLevel)
        pending = target
        pendingAtMs = nowMs()
        return target
    }

    /** Session level to show in the system volume UI. Drops the pending target once settled. */
    fun displayLevel(volume: PlayerVolume): Int {
        val p = activePending()
        if (p == null) pending = null
        return LockscreenVolume.current(volume.copy(level = p ?: volume.level))
    }

    private fun activePending(): Int? {
        val p = pending ?: return null
        return if (nowMs() - pendingAtMs <= settleMs) p else null
    }
}

/** What the notification/metadata depend on. Position is deliberately not part of it. */
internal data class RenderKey(
    val title: String?,
    val episode: String?,
    val artHash: Int,
    val durationMs: Long,
    val state: Int,
    val canSeek: Boolean,
    val canPlayPause: Boolean,
    val showPrevious: Boolean,
    val showNext: Boolean,
    val waiting: Boolean,
    val starting: String?,
    val finding: Boolean,
    val tvName: String,
    val hasSession: Boolean,
)

internal data class RenderDecision(val rebuildNotification: Boolean, val updatePlaybackState: Boolean)

/**
 * Avoids 4x/s notification work. PlaybackState extrapolates position by itself, so it is updated
 * only when the key changes, on a seek (position jump) or when drift exceeds [driftMs].
 */
internal class LockscreenRenderGate(private val driftMs: Long = 2_000L) {
    private var key: RenderKey? = null
    private var lastPos = 0L
    private var lastSpeed = 0f
    private var lastAt = 0L
    private var forceNext = false

    fun decide(next: RenderKey, positionMs: Long, speed: Float, nowMs: Long): RenderDecision {
        val keyChanged = next != key
        val expected = lastPos + ((nowMs - lastAt) * lastSpeed).toLong()
        // Playing: PlaybackState extrapolates, so only drift matters. Paused/buffering (speed 0):
        // any position change is a real seek and must show, however small.
        val drift = if (speed == 0f) positionMs != lastPos else abs(positionMs - expected) > driftMs
        val update = keyChanged || drift || forceNext
        forceNext = false
        if (keyChanged) key = next
        if (update) {
            lastPos = positionMs
            lastSpeed = speed
            lastAt = nowMs
        }
        return RenderDecision(rebuildNotification = keyChanged, updatePlaybackState = update)
    }

    /** Our own seek was just issued: refresh the PlaybackState on the next render. */
    fun noteSeek() { forceNext = true }

    fun reset() { key = null }
}
