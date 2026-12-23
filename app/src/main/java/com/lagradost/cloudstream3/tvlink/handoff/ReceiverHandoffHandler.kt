package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog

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
        val mapped = try {
            playbackMapper(handoff)
        } catch (error: Throwable) {
            TvLinkFailureLog.log("handoff-playback-map", error)
            sendRejectedIfLive(session, handoff.id, HandoffReason.unsupported, null)
            return false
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
        )
        val result = launcher.launch(request)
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
    }
}
