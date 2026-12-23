package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** Per-live-connection receiver authorization/session handle used by the handoff handler. */
interface ReceiverHandoffSession : TvLaunchSession {
    val authenticatedPeerId: String
    val sessionToken: String
    val sessionGeneration: Long

    /** Current live pinned authenticated session AND current play grant. */
    fun authorizePlay(): Boolean

    /** Sends a status only while this exact live session is still current/authorized. */
    fun sendStatus(status: HandoffStatus): Boolean
}

/**
 * Receiver handoff action gate: validates wire input, checks current live auth/pinned/play grant,
 * maps playback safely, drives TvLauncher, and emits RECEIVED/STARTED/REJECTED on the same session.
 */
class ReceiverHandoffHandler(
    private val launcher: TvLauncher,
    private val playbackMapper: suspend (Handoff) -> MappedWirePlayback = { WirePlaybackMapper.map(it) },
    private val launchTimeoutMs: Long = LAUNCH_TIMEOUT_MS,
) {
    private val lock = Any()
    private val recentIds = LinkedHashSet<String>()

    suspend fun handle(handoff: Handoff, session: ReceiverHandoffSession): Boolean {
        if (!session.isLive() || !session.authorizePlay()) return false
        try {
            HandoffValidation.validateHandoff(handoff)
        } catch (error: WireFormatException) {
            TvLinkFailureLog.log("handoff-validate", error)
            sendRejectedIfLive(session, handoff.id, HandoffReason.unsupported, null)
            return false
        }
        synchronized(lock) {
            if (handoff.id in recentIds) return false
            recentIds += handoff.id
            if (recentIds.size > MAX_RECENT_IDS) {
                recentIds.remove(recentIds.first())
            }
        }
        if (!session.isLive() || !session.authorizePlay()) return false
        if (!session.sendStatus(HandoffStatus(handoff.id, HandoffState.RECEIVED))) {
            return false
        }
        // launch10s starts at validated acceptance and covers mapping, cache, Transitioning and navigation.
        val operation = TvLaunchOperation()
        val result = try {
            withTimeout(launchTimeoutMs) { launchValidated(handoff, session, operation) }
        } catch (_: TimeoutCancellationException) {
            if (operation.end()) {
                TvLinkLog.log("op=handoff-launch class=Timeout")
                TvLaunchResult.Rejected(handoff.id, HandoffReason.not_ready)
            } else if (operation.awaitSettled()) {
                TvLaunchResult.Started(handoff.id, 0)
            } else {
                TvLaunchResult.Rejected(handoff.id, HandoffReason.not_ready)
            }
        } catch (cancel: CancellationException) {
            operation.end()
            throw cancel
        }
        return report(handoff, session, result)
    }

    private suspend fun launchValidated(
        handoff: Handoff,
        session: ReceiverHandoffSession,
        operation: TvLaunchOperation,
    ): TvLaunchResult {
        val mapped = try {
            playbackMapper(handoff)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            TvLinkFailureLog.log("handoff-playback-map", error)
            return TvLaunchResult.Rejected(handoff.id, HandoffReason.unsupported)
        }
        val request = TvLaunchRequest(
            handoffId = handoff.id,
            profile = mapped.profile,
            header = mapped.header,
            episode = mapped.episode,
            links = mapped.links,
            subtitles = mapped.subtitles,
            preferredLink = mapped.preferredLink,
            session = session,
            authenticatedPeerId = session.authenticatedPeerId,
            operation = operation,
        )
        return launcher.launch(request)
    }

    private fun report(
        handoff: Handoff,
        session: ReceiverHandoffSession,
        result: TvLaunchResult,
    ): Boolean {
        if (!session.isLive()) return false
        return when (result) {
            is TvLaunchResult.Started -> {
                session.sendStatus(HandoffStatus(handoff.id, HandoffState.STARTED))
                true
            }
            is TvLaunchResult.Rejected -> {
                session.sendStatus(
                    HandoffStatus(
                        id = handoff.id,
                        state = HandoffState.REJECTED,
                        reason = result.reason,
                        reasonDetail = result.reasonDetail,
                    ),
                )
                false
            }
        }
    }

    private fun sendRejectedIfLive(
        session: ReceiverHandoffSession,
        handoffId: String,
        reason: HandoffReason,
        detail: String?,
    ) {
        if (session.isLive()) {
            session.sendStatus(
                HandoffStatus(
                    id = handoffId,
                    state = HandoffState.REJECTED,
                    reason = reason,
                    reasonDetail = detail,
                ),
            )
        }
    }

    private companion object {
        const val MAX_RECENT_IDS = 64
        const val LAUNCH_TIMEOUT_MS = 10_000L
    }
}
