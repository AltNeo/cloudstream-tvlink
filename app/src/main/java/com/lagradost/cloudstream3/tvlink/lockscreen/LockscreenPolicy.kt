package com.lagradost.cloudstream3.tvlink.lockscreen

import android.view.KeyEvent
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** [view] is what the lock screen shows: the live view, or the last known one while [waiting]. */
internal data class LockscreenDecision(
    val wantService: Boolean,
    val holdLink: Boolean,
    val waiting: Boolean = false,
    val view: PlayerRemoteView? = null,
) {
    companion object { val OFF = LockscreenDecision(wantService = false, holdLink = false) }
}

/**
 * Pure rules for the phone lock-screen player. The TV is the source of truth, and once the
 * service is up it must survive gaps the shared remote view reports as "hidden":
 * - TV player closed (next episode opening): kept [CLOSE_GAP_MS], longer while 1B is searching
 *   for the next episode (see [LockscreenKeep]), never beyond [MAX_GAP_MS].
 * - Link lost: kept [LINK_GONE_GRACE_MS]; the view itself hides after ~10 s, so this is judged from
 *   the link state and the last known player, not from view visibility.
 * A user dismiss ends it for that player only; the TV is never touched.
 */
internal class LockscreenPolicy(
    private val graceMs: Long = LINK_GONE_GRACE_MS,
    private val closeGapMs: Long = CLOSE_GAP_MS,
    private val maxGapMs: Long = MAX_GAP_MS,
) {
    private var last: PlayerRemoteView? = null
    private var lostSinceMs: Long? = null
    private var closedSinceMs: Long? = null
    private var dismissedGen: String? = null

    fun dismiss(view: PlayerRemoteView) {
        dismissedGen = (last ?: view).playerGen ?: ANY_GEN
    }

    fun evaluate(
        view: PlayerRemoteView,
        linkReady: Boolean,
        nowMs: Long,
        keepUntilMs: Long = 0L,
    ): LockscreenDecision {
        val live = view.visible && view.active && linkReady && !view.reconnecting
        if (live) {
            last = view
            lostSinceMs = null
            closedSinceMs = null
            if (dismissedGen != null && dismissedGen == (view.playerGen ?: ANY_GEN)) return LockscreenDecision.OFF
            return LockscreenDecision(wantService = true, holdLink = true, view = view)
        }
        val known = last ?: return LockscreenDecision.OFF
        val linkLost = !linkReady || (view.visible && view.reconnecting)
        val expired = if (linkLost) {
            val since = lostSinceMs ?: nowMs.also { lostSinceMs = it }
            closedSinceMs = null
            nowMs - since > graceMs
        } else {
            lostSinceMs = null
            val since = closedSinceMs ?: nowMs.also { closedSinceMs = it }
            val limit = maxOf(closeGapMs, (keepUntilMs - since).coerceAtMost(maxGapMs))
            nowMs - since > limit
        }
        if (expired) {
            reset()
            return LockscreenDecision.OFF
        }
        if (dismissedGen != null && dismissedGen == (known.playerGen ?: ANY_GEN)) return LockscreenDecision.OFF
        return LockscreenDecision(wantService = true, holdLink = true, waiting = true, view = known)
    }

    private fun reset() {
        last = null
        lostSinceMs = null
        closedSinceMs = null
        dismissedGen = null
    }

    companion object {
        const val LINK_GONE_GRACE_MS = 5 * 60 * 1_000L
        const val CLOSE_GAP_MS = 90_000L
        const val MAX_GAP_MS = 3 * 60 * 1_000L
        private const val ANY_GEN = "?"
    }
}

/** Media-session / notification-card decision while another phone player has focus. */
internal data class LockscreenMediaMode(
    val sessionActive: Boolean,
    val remoteVolume: Boolean,
    val mediaCardVisible: Boolean,
)

internal object LockscreenMediaPolicy {
    fun blocked(localPlayerOpen: Boolean, localMusicActive: Boolean, castActive: Boolean): Boolean =
        localPlayerOpen || localMusicActive || castActive

    fun mode(localPlayerOpen: Boolean, localMusicActive: Boolean, castActive: Boolean): LockscreenMediaMode =
        if (blocked(localPlayerOpen, localMusicActive, castActive)) {
            LockscreenMediaMode(sessionActive = false, remoteVolume = false, mediaCardVisible = false)
        } else {
            LockscreenMediaMode(sessionActive = true, remoteVolume = true, mediaCardVisible = true)
        }
}

/** Maps headset/Bluetooth media key events to the same TV action strings as the session callback. */
internal object MediaButtonPolicy {
    fun actionFor(keyCode: Int, action: Int, repeatCount: Int, playing: Boolean): String? {
        if (action != KeyEvent.ACTION_DOWN || repeatCount != 0) return null
        return when (keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                if (playing) TvLinkPhoneService.ACTION_PAUSE else TvLinkPhoneService.ACTION_PLAY
            KeyEvent.KEYCODE_MEDIA_PLAY -> TvLinkPhoneService.ACTION_PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> TvLinkPhoneService.ACTION_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> TvLinkPhoneService.ACTION_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> TvLinkPhoneService.ACTION_PREV
            else -> null
        }
    }
}

/** 1B calls [expectNext] while it searches for the next episode, so the TV-closed gap is extended. */
internal object LockscreenKeep {
    @Volatile var untilMs: Long = 0L
        private set

    fun expectNext(durationMs: Long, nowMs: Long = System.nanoTime() / 1_000_000L) {
        untilMs = nowMs + durationMs.coerceIn(0L, LockscreenPolicy.MAX_GAP_MS)
    }

    fun clear() { untilMs = 0L }
}

/** Notification permission is only needed on Android 13+; ask at most once, in context. */
internal object NotificationAskPolicy {
    fun shouldAsk(sdk: Int, granted: Boolean, alreadyAsked: Boolean): Boolean =
        sdk >= 33 && !granted && !alreadyAsked
}

/**
 * Ask for the notification permission at most once, and only mark it asked when the dialog was
 * really requested. [request] returns false when it could not (no foreground host, failure).
 * Returns true once settled.
 */
internal fun askNotificationOnce(
    sdk: Int,
    granted: Boolean,
    alreadyAsked: Boolean,
    request: () -> Boolean,
    markAsked: () -> Unit,
): Boolean {
    if (!NotificationAskPolicy.shouldAsk(sdk, granted, alreadyAsked)) return true
    if (!request()) return false
    markAsked()
    return true
}

/** Plain values for the platform PlaybackState; kept free of framework types for unit tests. */
internal data class LockscreenPlayback(
    val state: Int,
    val positionMs: Long,
    val speed: Float,
    val canSeek: Boolean,
    val canPlayPause: Boolean,
    val showPrevious: Boolean,
    val showNext: Boolean,
) {
    companion object {
        // android.media.session.PlaybackState values.
        const val STATE_NONE = 0
        const val STATE_PAUSED = 2
        const val STATE_PLAYING = 3
        const val STATE_BUFFERING = 6

        fun from(view: PlayerRemoteView, nav: TvLinkEpisodeNav, waiting: Boolean = false): LockscreenPlayback {
            val state = when {
                !view.visible || !view.active -> STATE_NONE
                view.buffering -> STATE_BUFFERING
                view.playing -> STATE_PLAYING
                else -> STATE_PAUSED
            }
            if (waiting) {
                return LockscreenPlayback(STATE_PAUSED, view.positionMs.coerceAtLeast(0L), 0f, false, false, false, false)
            }
            val ok = state != STATE_NONE && !view.reconnecting
            return LockscreenPlayback(
                state = state,
                positionMs = view.positionMs.coerceAtLeast(0L),
                speed = if (state == STATE_PLAYING) 1f else 0f,
                canSeek = ok && view.canSeek,
                canPlayPause = ok && view.canPlayPause,
                showPrevious = ok && nav.hasPrevious(),
                showNext = ok && nav.hasNext(),
            )
        }
    }
}

/** Volume-key mapping: the media session works in 0..(max-min); the TV in min..max. */
internal object LockscreenVolume {
    fun maxSteps(v: PlayerVolume): Int = (v.max - v.min).coerceAtLeast(0)
    fun current(v: PlayerVolume): Int = (v.level - v.min).coerceIn(0, maxSteps(v))
    fun toTvLevel(v: PlayerVolume, sessionLevel: Int): Int =
        (v.min + sessionLevel).coerceIn(v.min, v.max)
    fun adjusted(v: PlayerVolume, direction: Int): Int =
        toTvLevel(v, (current(v) + direction.coerceIn(-1, 1)))
}

/** What slice 1B fills in. Hidden in the notification until it reports an episode. */
internal interface TvLinkEpisodeNav {
    /** Changes whenever hasPrevious/hasNext change, so the notification re-renders. */
    val version: StateFlow<Int>
    fun hasPrevious(): Boolean
    fun hasNext(): Boolean
    fun previous()
    fun next()
}

internal object NoEpisodeNav : TvLinkEpisodeNav {
    override val version: StateFlow<Int> = MutableStateFlow(0)
    override fun hasPrevious(): Boolean = false
    override fun hasNext(): Boolean = false
    override fun previous() {}
    override fun next() {}
}

internal object TvLinkEpisodeNavRegistry {
    private val current = MutableStateFlow<TvLinkEpisodeNav>(NoEpisodeNav)
    val navFlow: StateFlow<TvLinkEpisodeNav> = current
    var nav: TvLinkEpisodeNav
        get() = current.value
        set(value) { current.value = value }
}
