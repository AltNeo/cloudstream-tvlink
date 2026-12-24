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
    /** The TV answered with a remote status for this session (old TVs never do). */
    val supported: Boolean = false,
    val front: Boolean = true,
    val volume: Boolean = false,
    val edit: RemoteEdit? = null,
    val heldKey: RemoteKeyCode? = null,
    /** Text to show in the phone box: the TV's text when the field changes, else what was typed. */
    val text: String = "",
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

    fun start() {
        synchronized(lock) { if (started) return; started = true }
        scope.launch {
            for ((payload, target) in outbox) {
                // Never fire on a different session than the one the user acted on.
                if (!sameSession(current, target)) continue
                try { send(payload, target) } catch (_: Throwable) { }
            }
        }
        scope.launch {
            targets.collect { list -> onTarget(list.firstOrNull()) }
        }
    }

    private fun sameSession(a: TvLinkPhoneTarget?, b: TvLinkPhoneTarget) =
        a != null && a.peerId == b.peerId && a.sessionToken == b.sessionToken &&
            a.sessionGeneration == b.sessionGeneration

    private fun onTarget(target: TvLinkPhoneTarget?) = synchronized(lock) {
        if (target != null && sameSession(current, target)) return@synchronized
        current = target
        beat?.cancel(); beat = null // lost link releases a held key; nothing replays on reconnect
        debounce?.cancel(); debounce = null
        lastSq = -1L
        typed = ""
        mutable.value = PhoneRemoteState(linked = target != null)
    }

    fun onStatus(target: TvLinkPhoneTarget, status: RemoteStatus) = synchronized(lock) {
        if (!sameSession(current, target) || status.sq <= lastSq) return@synchronized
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
