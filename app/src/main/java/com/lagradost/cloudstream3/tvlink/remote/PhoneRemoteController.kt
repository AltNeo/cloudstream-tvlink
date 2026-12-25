package com.lagradost.cloudstream3.tvlink.remote

import com.lagradost.cloudstream3.lanlink.wire.RemoteEdit
import com.lagradost.cloudstream3.lanlink.wire.RemoteKey
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyPhase
import com.lagradost.cloudstream3.lanlink.wire.RemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.RemoteStatus
import com.lagradost.cloudstream3.lanlink.wire.RemoteSubmit
import com.lagradost.cloudstream3.lanlink.wire.RemoteText
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class PhoneRemoteState(
    /** A live session with the TV exists. */
    val linked: Boolean = false,
    /** Lost a previously live session and is waiting for reconnect. */
    val reconnecting: Boolean = false,
    /** The TV answered with a remote status for this session (old TVs never do). */
    val supported: Boolean = false,
    val front: Boolean = true,
    val volume: Boolean = false,
    val edit: RemoteEdit? = null,
    val heldKey: RemoteKeyCode? = null,
    /** Text to show in the phone box: the TV's text when the field changes, else what was typed. */
    val text: String = "",
    /** Last time any TV Link message arrived (controller clock); only tracked while the TV is unconfirmed. */
    val lastTvMessageMs: Long = -1L,
)

/**
 * Phone side of the remote. Keys go out in order over the exact live session and are dropped, never
 * queued, when there is none; a held key is released locally when the link is lost (the TV releases
 * its own copy). Typing is debounced and latest-wins. Text is never logged or persisted.
 */
internal class PhoneRemoteController(
    private val scope: CoroutineScope,
    private val targets: StateFlow<List<TvLinkPhoneTarget>>,
    private val send: suspend (Any, TvLinkPhoneTarget) -> Boolean,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val debounceMs: Long = 150L,
    private val beatMs: Long = 400L,
    private val adoptQuietMs: Long = 1_500L,
    /** Debounce/heartbeat wait; injectable so simulations can run on a virtual clock. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** Where socket writes run: never the main thread. One consumer awaits each send, so order holds. */
    private val sendContext: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO,
) {
    private val mutable = MutableStateFlow(PhoneRemoteState())
    val state: StateFlow<PhoneRemoteState> = mutable
    private val lock = Any()
    private val outbox = Channel<Pair<Any, TvLinkPhoneTarget>>(Channel.UNLIMITED)
    private var current: TvLinkPhoneTarget? = null
    private var ks = 0L
    private var ts = 0L
    private var lastSq = -1L
    private var beat: Job? = null
    private var debounce: Job? = null
    private var lastTypedAt = -1_000_000L
    private var typed: String = ""
    private var started = false
    private var lastTvMessage = -1L
    /** Latest status per session that arrived before that session was attached (first-status race). */
    private val early = LinkedHashMap<String, Pair<TvLinkPhoneTarget, RemoteStatus>>()

    fun start() {
        synchronized(lock) { if (started) return; started = true }
        scope.launch {
            for ((payload, target) in outbox) {
                // Never fire on a different session than the one the user acted on.
                if (!sameSession(current, target)) continue
                try { kotlinx.coroutines.withContext(sendContext) { send(payload, target) } } catch (_: Throwable) { }
            }
        }
        scope.launch {
            targets.collect { list -> onTarget(list.firstOrNull()) }
        }
    }

    private fun sameSession(a: TvLinkPhoneTarget?, b: TvLinkPhoneTarget) =
        a != null && a.peerId == b.peerId && a.sessionToken == b.sessionToken &&
            a.sessionGeneration == b.sessionGeneration

    private fun key(t: TvLinkPhoneTarget) = "${t.peerId}/${t.sessionToken}/${t.sessionGeneration}"

    private fun onTarget(target: TvLinkPhoneTarget?) = synchronized(lock) {
        if (target != null && sameSession(current, target)) return@synchronized
        val hadLiveLink = current != null && mutable.value.linked
        current = target
        beat?.cancel(); beat = null // lost link releases a held key; nothing replays on reconnect
        debounce?.cancel(); debounce = null
        lastSq = -1L
        typed = ""
        mutable.value = PhoneRemoteState(
            linked = target != null,
            reconnecting = target == null && hadLiveLink,
            lastTvMessageMs = lastTvMessage,
        )
        if (target == null) {
            early.clear()
        } else {
            // Replay a status that raced ahead of the attach; drop buffered ones of other sessions.
            val buffered = early.remove(key(target))
            early.clear()
            if (buffered != null) applyStatus(target, buffered.second)
        }
    }

    /** Any inbound TV Link payload for [target]'s session (including remote status). */
    fun onInbound(target: TvLinkPhoneTarget, payload: Any) = synchronized(lock) {
        lastTvMessage = nowMs()
        if (sameSession(current, target) && !mutable.value.supported) {
            mutable.value = mutable.value.copy(lastTvMessageMs = lastTvMessage)
        }
        if (payload is RemoteStatus) onStatusLocked(target, payload)
    }

    /** True when the TV said something in the last [windowMs]. */
    fun heardRecently(windowMs: Long = 10_000L): Boolean = synchronized(lock) {
        lastTvMessage >= 0 && nowMs() - lastTvMessage < windowMs
    }

    fun onStatus(target: TvLinkPhoneTarget, status: RemoteStatus) = synchronized(lock) { onStatusLocked(target, status) }

    private fun onStatusLocked(target: TvLinkPhoneTarget, status: RemoteStatus) {
        if (!sameSession(current, target)) {
            // Not attached yet: keep the latest per session (bounded) and replay on attach.
            val k = key(target)
            val prev = early[k]
            if (prev == null || status.sq > prev.second.sq) early[k] = target to status
            while (early.size > 4) early.remove(early.keys.first())
            return
        }
        applyStatus(target, status)
    }

    private fun applyStatus(target: TvLinkPhoneTarget, status: RemoteStatus) {
        if (status.sq <= lastSq) return
        lastSq = status.sq
        val old = mutable.value
        val edit = status.edit
        val sameField = edit != null && old.edit?.gen == edit.gen
        val tvText = edit?.text // null for password fields: never sent by the TV
        val adopt = edit != null && tvText != null &&
            (!sameField || (tvText != typed && nowMs() - lastTypedAt > adoptQuietMs))
        if (!sameField) typed = ""
        if (adopt) typed = tvText!!
        mutable.value = old.copy(
            supported = true, front = status.front, volume = status.volume, edit = edit,
            text = when {
                edit == null -> ""
                adopt -> tvText!!
                sameField -> old.text
                else -> ""
            },
        )
    }

    // ---- keys ---------------------------------------------------------------------------

    fun keyDown(key: RemoteKeyCode) {
        synchronized(lock) {
            val target = current ?: return // no link: dropped, never queued
            beat?.cancel()
            mutable.value = mutable.value.copy(heldKey = key)
            outbox.trySend(RemoteKey(++ks, key, RemoteKeyPhase.down) to target)
            beat = scope.launch {
                while (true) {
                    sleep(beatMs)
                    synchronized(lock) {
                        if (!sameSession(current, target)) return@launch
                        outbox.trySend(RemoteKey(++ks, key, RemoteKeyPhase.hold) to target)
                    }
                }
            }
        }
    }

    fun keyUp(key: RemoteKeyCode) {
        synchronized(lock) {
            if (mutable.value.heldKey != key) return
            beat?.cancel(); beat = null
            mutable.value = mutable.value.copy(heldKey = null)
            val target = current ?: return
            outbox.trySend(RemoteKey(++ks, key, RemoteKeyPhase.up) to target)
        }
    }

    /** Screen closed (or composition disposed) while a key is held: release it now. */
    fun releaseHeld() {
        val key = mutable.value.heldKey ?: return
        keyUp(key)
    }

    fun tap(key: RemoteKeyCode) { keyDown(key); keyUp(key) }

    // ---- typing -------------------------------------------------------------------------

    fun setText(text: String) {
        val value = text.take(RemoteLimits.MAX_TEXT_CHARS)
        synchronized(lock) {
            val edit = mutable.value.edit ?: return
            val target = current ?: return
            typed = value
            lastTypedAt = nowMs()
            mutable.value = mutable.value.copy(text = value)
            debounce?.cancel()
            debounce = scope.launch {
                sleep(debounceMs)
                synchronized(lock) {
                    if (!sameSession(current, target) || mutable.value.edit?.gen != edit.gen) return@launch
                    outbox.trySend(RemoteText(edit.gen, ++ts, typed) to target)
                }
            }
        }
    }

    fun submit() {
        synchronized(lock) {
            val edit = mutable.value.edit ?: return
            val target = current ?: return
            debounce?.cancel(); debounce = null
            outbox.trySend(RemoteText(edit.gen, ++ts, typed) to target) // flush the latest text first
            outbox.trySend(RemoteSubmit(edit.gen, ++ts) to target)
        }
    }
}
