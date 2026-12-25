package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerCommand
import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteConfirmation
import com.lagradost.cloudstream3.lanlink.remote.PhonePlayerRemote
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenKeep
import com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenPolicy
import com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNav
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal interface PhonePlayerObserver {
    fun onSessionConnected(session: PlayerRemoteSession)
    fun onSessionDisconnected(session: PlayerRemoteSession)
    fun onSnapshot(target: PlayerRemoteSession, snapshot: PlayerSnapshot)
}

internal fun TvLinkPhoneTarget.toPlayerRemoteSession(): PlayerRemoteSession =
    PlayerRemoteSession(
        peerId = peerId,
        sessionToken = sessionToken,
        sessionGeneration = sessionGeneration,
        tvName = displayName?.takeIf { it.isNotBlank() } ?: "TV",
    )

/**
 * Phone-side holder around the pure [PhonePlayerRemote]: shared state for rotation, bounded
 * off-main command sends and a lightweight ticker for pending/retention deadlines.
 */
internal class TvLinkPlayerController(
    private val scope: CoroutineScope,
    private val stateSink: MutableStateFlow<PlayerRemoteView> = MutableStateFlow(PlayerRemoteView()),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val sendCommand: suspend (OutgoingPlayerCommand) -> Boolean,
    private val sendOptionCommand: suspend (OutgoingPlayerOptionCommand) -> Boolean = { false },
    private val sendVolumeCommand: suspend (OutgoingPlayerVolumeCommand) -> Boolean = { false },
    private val sendEpisodeCommand: suspend (OutgoingPlayerEpisodeCommand) -> Boolean = { false },
    private val log: (String) -> Unit = {},
) : PhonePlayerObserver, TvLinkEpisodeNav {
    private val lock = Any()
    private val model = PhonePlayerRemote(newId)
    val state: StateFlow<PlayerRemoteView> = stateSink
    private val episodeNavVersionFlow = MutableStateFlow(0)
    /** Stable API for lock-screen/notification Previous/Next rendering (1C). */
    val episodeNavVersion: StateFlow<Int> = episodeNavVersionFlow
    /** 1C TvLinkEpisodeNav-compatible version flow. */
    override val version: StateFlow<Int> get() = episodeNavVersionFlow
    private var lastHasPrev = false
    private var lastHasNext = false
    private var ticker: Job? = null
    private var started = false

    override fun hasPrevious(): Boolean = state.value.hasPrev
    override fun hasNext(): Boolean = state.value.hasNext
    override fun previous() = sendEpisode(PlayerEpisodeAction.previous)
    override fun next() = sendEpisode(PlayerEpisodeAction.next)

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
            updateTickerLocked()
        }
    }

    override fun onSessionConnected(session: PlayerRemoteSession) {
        synchronized(lock) {
            if (model.onSessionConnected(session, nowMs())) publishLocked()
            updateTickerLocked()
        }
    }

    override fun onSessionDisconnected(session: PlayerRemoteSession) {
        synchronized(lock) {
            if (model.onSessionDisconnected(session, nowMs())) publishLocked()
            updateTickerLocked()
        }
    }

    override fun onSnapshot(target: PlayerRemoteSession, snapshot: PlayerSnapshot) {
        val confirmation: PlayerRemoteConfirmation?
        val skippedAction: PlayerAction?
        synchronized(lock) {
            val changed = model.onSnapshot(target, snapshot, nowMs())
            if (changed) publishLocked()
            updateTickerLocked()
            confirmation = model.takeConfirmation()
            skippedAction = model.takeSkippedConfirmation()
        }
        sendQueuedVolume()
        confirmation?.let { confirmed ->
            log(
                "player-latency stage=phone-confirm action=${confirmed.action.name} " +
                    "click_to_confirm_ms=${boundedMs(confirmed.elapsedMs)}",
            )
        }
        skippedAction?.let { action ->
            log(
                "player-latency stage=phone-confirm-skipped action=${action.name} " +
                    "reason=baseline_match",
            )
        }
    }

    fun send(action: PlayerAction, arg: Long? = null) {
        val clickAtMs = nowMs()
        val outgoing = synchronized(lock) {
            val next = model.issueCommand(action, arg, clickAtMs) ?: return
            publishLocked()
            updateTickerLocked()
            next
        }
        val issuedAtMs = nowMs()
        val clickToIssuedMs = boundedMs(issuedAtMs - clickAtMs)
        scope.launch {
            val ok = try {
                sendCommand(outgoing)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
            val doneAtMs = nowMs()
            log(
                "player-latency stage=phone-send action=${action.name} " +
                    "click_to_issued_ms=$clickToIssuedMs " +
                    "issued_to_write_ms=${boundedMs(doneAtMs - issuedAtMs)} " +
                    "click_to_sent_ms=${boundedMs(doneAtMs - clickAtMs)} " +
                    "result=${if (ok) "ok" else "failed"}",
            )
        }
    }

    fun selectOption(group: PlayerOptionGroup, optionId: Long) {
        val outgoing = synchronized(lock) {
            val next = model.issueOptionCommand(group, optionId, nowMs()) ?: return
            publishLocked()
            updateTickerLocked()
            next
        }
        scope.launch {
            val ok = try {
                sendOptionCommand(outgoing)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
            if (!ok) log("player-option group=${outgoing.command.group.name} send=failed")
        }
    }

    fun sendEpisode(action: PlayerEpisodeAction) {
        val outgoing = synchronized(lock) {
            val next = model.issueEpisodeCommand(action, nowMs()) ?: return
            publishLocked()
            updateTickerLocked()
            next
        }
        scope.launch {
            val ok = try {
                sendEpisodeCommand(outgoing)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
            if (!ok) log("player-episode action=${action.name} send=failed")
        }
    }

    fun setVolume(level: Int) {
        val outgoing = synchronized(lock) {
            val next = model.issueVolumeCommand(level, nowMs()) ?: return
            publishLocked()
            updateTickerLocked()
            next
        }
        dispatchVolume(outgoing)
    }

    /** Latest-wins volume: the newest target goes out once the previous one is confirmed or timed out. */
    private fun sendQueuedVolume() {
        val outgoing = synchronized(lock) {
            val next = model.takeQueuedVolume(nowMs()) ?: return
            publishLocked()
            updateTickerLocked()
            next
        }
        dispatchVolume(outgoing)
    }

    private fun dispatchVolume(outgoing: OutgoingPlayerVolumeCommand) {
        scope.launch {
            val ok = try {
                sendVolumeCommand(outgoing)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
            if (!ok) log("player-volume send=failed")
        }
    }

    private fun boundedMs(value: Long): Long = value.coerceIn(0L, MAX_REPORTED_MS)

    private fun updateTickerLocked() {
        val needed = started && model.needsTicker()
        if (needed) {
            if (ticker == null) {
                ticker = scope.launch {
                    while (isActive) {
                        delay(TICK_MS)
                        val keepGoing = synchronized(lock) {
                            if (model.tick(nowMs())) publishLocked()
                            if (!started || !model.needsTicker()) {
                                ticker = null
                                false
                            } else {
                                true
                            }
                        }
                        sendQueuedVolume()
                        if (!keepGoing) return@launch
                    }
                }
            }
        } else if (ticker != null) {
            ticker?.cancel()
            ticker = null
        }
    }

    private fun publishLocked() {
        val next = model.view
        stateSink.value = next
        if (next.hasPrev != lastHasPrev || next.hasNext != lastHasNext) {
            lastHasPrev = next.hasPrev
            lastHasNext = next.hasNext
            episodeNavVersionFlow.value += 1
        }
        // While the TV is prefetching/counting down/finding the next episode, keep the lock-screen
        // service's link hold alive for the bounded next-episode window so it can still answer.
        if (next.expectingNext) {
            LockscreenKeep.expectNext(LockscreenPolicy.MAX_GAP_MS, nowMs())
        } else if (next.visible && next.active) {
            LockscreenKeep.clear()
        }
    }

    private companion object {
        const val TICK_MS = 250L
        const val MAX_REPORTED_MS = 3_600_000L
    }
}
