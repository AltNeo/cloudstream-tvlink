package com.lagradost.cloudstream3.tvlink.handoff

import android.content.Context
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.tvlink.BindingConsentText
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLocalPlayer
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/** A saved TV as the phone sees it right now. Names are display text only. */
internal data class TvTarget(
    val peerId: String,
    val name: String,
    /** Live pinned session is up and authenticated. */
    val ready: Boolean,
    /** The peer holds a `play` grant. */
    val playGranted: Boolean,
    /** Paired peer exists even when currently disconnected (Connecting phase allowed). */
    val paired: Boolean = ready,
) {
    val sendable: Boolean get() = paired && playGranted
    override fun toString(): String = "TvTarget(ready=$ready, playGranted=$playGranted)"
}

/** Everything upstream resolved for one click. Never printed: contains links and headers. */
internal class SendToTvRequest(
    val episode: ResultEpisode,
    val links: List<ExtractorLink>,
    val subtitles: List<SubtitleData>,
    /** Opaque id of this send. The backend tags every status for it with the same id. */
    val operationId: String = UUID.randomUUID().toString(),
    /** Optional CW request correlation carried on the resulting Handoff. */
    val correlationId: String? = null,
    /** Optional transient header metadata for CW resolution (never written to phone disk cache). */
    val headerOverride: DownloadObjects.DownloadHeaderCached? = null,
    /** Bounded adjacent episode metadata (previous/next) for TV previous/next labels. */
    val siblings: List<ResultEpisode> = emptyList(),
) {
    override fun toString(): String = "SendToTvRequest(links=${links.size}, subs=${subtitles.size})"
}

internal enum class HandoffFailure {
    NOT_READY, PROFILE_LOCKED, PROFILE_MISMATCH, UNSUPPORTED, BUSY,
    DISCONNECTED, TIMEOUT, CONSENT_TIMEOUT, PHONE_PROFILE_LOCKED, NO_LINKS,
    CONNECT_FAILED,
}

/** Source name and how many of its resources were dropped. No URLs or secrets. */
internal data class DroppedSource(val name: String, val count: Int)

/** Redacted phone-side status. Holds names, reasons and counts only. */
internal sealed interface TvHandoffStatus {
    data object Idle : TvHandoffStatus
    data class Sending(val tvName: String, val drops: List<DroppedSource> = emptyList()) : TvHandoffStatus
    data class Playing(val tvName: String, val drops: List<DroppedSource> = emptyList()) : TvHandoffStatus
    data class CantPlay(
        val tvName: String,
        val failure: HandoffFailure,
        /** Profile display name for PROFILE_MISMATCH only. */
        val detail: String? = null,
        /** True only for DISCONNECTED: the user may explicitly play on the phone instead. */
        val canPlayHere: Boolean = false,
    ) : TvHandoffStatus
    /** Consent was cancelled or declined on either device. */
    data object Declined : TvHandoffStatus
}

/** A status for one send. [operationId] must equal [SendToTvRequest.operationId]; null is ignored. */
internal data class TvHandoffUpdate(val operationId: String?, val status: TvHandoffStatus) {
    override fun toString(): String = "TvHandoffUpdate(status=${status.javaClass.simpleName})"
}

/**
 * The only thing the UI needs from the runtime. The backend owns profile consent and session
 * sending; the UI never approves anything. P1.7a provides the real implementation.
 */
internal interface TvLinkHandoffBackend {
    /** Paired TVs with live readiness and grants. */
    val targets: StateFlow<List<TvTarget>>

    /**
     * Redacted status, tagged with the operation it belongs to. The UI ignores updates whose id is
     * not the current send, so a stale or late status can never change a newer card.
     */
    val status: StateFlow<TvHandoffUpdate>

    /** Re-check that [peerId] is still connected with a play grant, right before sending. */
    fun isSendable(peerId: String): Boolean

    /**
     * Starts consent if needed, then sends. Suspends until the handoff is handed to the session
     * owner; progress and result arrive on [status]. Must not run on the main thread.
     */
    suspend fun send(peerId: String, request: SendToTvRequest)

    /** Cancels/dismisses this UI operation only; stale operation ids have no effect. */
    fun cancel(operationId: String) {}
}

/** Exact phone copy. Consent words are shared with [BindingConsentText]. */
internal object HandoffText {
    fun safeTvName(raw: String): String = BindingConsentText.clean(raw, "TV")
    fun sending(tv: String) = BindingConsentText.sending(safeTvName(tv))
    fun connecting(tv: String) = "Connecting to ${safeTvName(tv)}..."
    fun playing(tv: String) = "Playing on ${safeTvName(tv)}"
    fun headline(tv: String) = "Can't play on ${safeTvName(tv)}"
    const val PICKER_TITLE = "Send to TV"
    const val UNAVAILABLE_ROW = "Open CloudStream on TV"
    const val PLAY_HERE = "Play here"
    const val DISMISS = "Dismiss"
    const val ALREADY_SENDING = "Already sending to TV"

    fun reason(failure: HandoffFailure, detail: String? = null): String = when (failure) {
        HandoffFailure.NOT_READY -> "TV isn't ready"
        HandoffFailure.CONNECT_FAILED ->
            "Can't reach ${safeTvName(detail.orEmpty())}. Open CloudStream on the TV and try again"
        HandoffFailure.PROFILE_LOCKED, HandoffFailure.PHONE_PROFILE_LOCKED -> BindingConsentText.PIN_LOCKED
        HandoffFailure.PROFILE_MISMATCH -> {
            val profile = detail?.let { BindingConsentText.clean(it, "") }.orEmpty()
            if (profile.isEmpty()) "Switch the TV profile" else "Switch TV profile to $profile"
        }
        HandoffFailure.UNSUPPORTED -> "The TV cannot play this type of source yet"
        HandoffFailure.BUSY -> "TV is busy"
        HandoffFailure.DISCONNECTED -> "TV disconnected \u2014 play here?"
        HandoffFailure.TIMEOUT -> "TV didn't answer"
        HandoffFailure.CONSENT_TIMEOUT -> BindingConsentText.TIMED_OUT
        HandoffFailure.NO_LINKS -> "No streams found for this title"
    }

    /** Per-source counts from the mapper's drop report, in a stable order. */
    fun dropsOf(dropped: Map<String, WireMapperDropCounts>): List<DroppedSource> =
        dropped.filterValues { it.dropped > 0 }
            .map { (name, counts) -> DroppedSource(name, counts.dropped) }
            .sortedBy { it.name }
}

internal const val HANDOFF_PLAYING_CARD_MS = 4_000L

/** Choosing among several paired TVs. Every paired row is enabled; readiness explains offline/grant. */
internal data class TvPicker(val rows: List<TvTarget>)

internal fun tvTargetReadiness(row: TvTarget): String = when {
    row.ready && row.playGranted -> "Connected"
    row.ready && !row.playGranted -> "No play permission"
    else -> "Not connected"
}

internal fun tvTargetLabel(row: TvTarget): String =
    "${HandoffText.safeTvName(row.name)}: ${tvTargetReadiness(row)}"

internal data class HandoffUiState(
    val picker: TvPicker? = null,
    val status: TvHandoffStatus = TvHandoffStatus.Idle,
    /** Non-destructive feedback while the active operation stays visible. */
    val notice: String? = null,
    /** Exact connecting copy while the selected paired TV reconnects (core owns deadline/effect). */
    val connecting: String? = null,
    /** True only for a connect failure with a held request; Retry starts a fresh operation. */
    val retryable: Boolean = false,
    /** Captured when this operation began; used for the local-player failure exception. */
    val startedInLocalPlayer: Boolean = false,
) {
    val visible: Boolean get() = picker != null || status != TvHandoffStatus.Idle || notice != null || connecting != null
}

/**
 * UI-side flow around the backend: picker, recheck after resolution, explicit local fallback.
 * Main-thread owner. Each [begin] is one operation: its send job is tracked and cancelled, and
 * anything tagged with an older operation id (status, exception) is ignored. The request is held
 * in memory only while a fallback can still be offered, and is dropped on success, a terminal
 * failure without fallback, [clear] or [playHere].
 */
internal class SendToTvController(
    private val backend: TvLinkHandoffBackend,
    private val scope: CoroutineScope,
    private val localPlayerOpen: () -> Boolean = { TvLinkLocalPlayer.isOpen },
    private val playingCardMs: Long = HANDOFF_PLAYING_CARD_MS,
    /** Explicit user choice only: the host plays the request on the phone. Never called automatically. */
    private val playHere: (SendToTvRequest) -> Unit,
) {
    private val mutable = MutableStateFlow(HandoffUiState())
    val state: StateFlow<HandoffUiState> = mutable

    private var currentOp: String? = null
    private var terminal = false
    private var held: SendToTvRequest? = null
    private var sendJob: Job? = null
    private var playingHideJob: Job? = null
    private var startedInLocalPlayer = false
    private var lastTvName: String = "TV"
    private var activePeerId: String? = null
    private var connectingPeerId: String? = null

    init {
        scope.launch { backend.status.collect(::onBackendUpdate) }
        scope.launch {
            backend.targets.collect { targets ->
                val peer = connectingPeerId ?: return@collect
                if (targets.firstOrNull { it.peerId == peer }?.ready == true) {
                    connectingPeerId = null
                    mutable.value = mutable.value.copy(connecting = null)
                }
            }
        }
    }

    /** Whether Send to TV is offered: any paired TV, independent of live readiness/grant. */
    fun hasPairedTarget(): Boolean = backend.targets.value.any { it.paired }

    /** Existing live-sendable predicate retained for callers that need connected+grant. */
    fun hasSendableTarget(): Boolean = backend.targets.value.any { it.sendable }

    /** Called after upstream has resolved every link. Re-reads readiness at this moment. */
    fun begin(request: SendToTvRequest) {
        // A second send while the first operation is still active is rejected without
        // invalidating/hiding it: its send job, prompt, session and deadline stay intact.
        if (currentOp != null && !terminal) {
            mutable.value = mutable.value.copy(notice = HandoffText.ALREADY_SENDING)
            return
        }
        invalidate()
        startedInLocalPlayer = localPlayerOpen()
        mutable.value = HandoffUiState(startedInLocalPlayer = startedInLocalPlayer)
        currentOp = request.operationId
        held = request
        val targets = backend.targets.value
        targets.firstOrNull()?.let { lastTvName = it.name }
        if (request.links.isEmpty()) {
            fail(HandoffFailure.NO_LINKS, canPlayHere = false)
            return
        }
        val paired = targets.filter { it.paired }
        when {
            paired.isEmpty() -> fail(HandoffFailure.DISCONNECTED, canPlayHere = true)
            paired.size == 1 -> send(paired[0], request)
            else -> mutable.value = HandoffUiState(
                picker = TvPicker(paired),
                startedInLocalPlayer = startedInLocalPlayer,
            )
        }
    }

    /** Explicit immutable peer target from the H7 Play chooser; no picker and no global selection. */
    fun beginForPeer(peerId: String, request: SendToTvRequest) {
        if (currentOp != null && !terminal) {
            mutable.value = mutable.value.copy(notice = HandoffText.ALREADY_SENDING)
            return
        }
        val target = backend.targets.value.firstOrNull { it.peerId == peerId && it.paired }
        if (target == null) {
            invalidate()
            startedInLocalPlayer = localPlayerOpen()
            mutable.value = HandoffUiState(startedInLocalPlayer = startedInLocalPlayer)
            currentOp = request.operationId
            held = request
            fail(HandoffFailure.DISCONNECTED, canPlayHere = true)
            return
        }
        invalidate()
        startedInLocalPlayer = localPlayerOpen()
        mutable.value = HandoffUiState(startedInLocalPlayer = startedInLocalPlayer)
        currentOp = request.operationId
        held = request
        send(target, request)
    }

    /** Retry a connect failure: fresh request/operation id, new actor-owned 10 s deadline. */
    fun retry() {
        val old = held ?: return
        val peer = activePeerId ?: return
        val offered = mutable.value.status as? TvHandoffStatus.CantPlay
        if (offered == null || offered.failure != HandoffFailure.CONNECT_FAILED || !mutable.value.retryable) return
        val target = backend.targets.value.firstOrNull { it.peerId == peer && it.paired }
        val fresh = SendToTvRequest(old.episode, old.links, old.subtitles, siblings = old.siblings)
        invalidate()
        startedInLocalPlayer = localPlayerOpen()
        mutable.value = HandoffUiState(startedInLocalPlayer = startedInLocalPlayer)
        currentOp = fresh.operationId
        held = fresh
        if (target == null) {
            fail(HandoffFailure.DISCONNECTED, canPlayHere = true)
        } else {
            send(target, fresh)
        }
    }

    fun choose(peerId: String) {
        val request = held ?: return
        if (mutable.value.picker == null || currentOp != request.operationId) return
        if (mutable.value.notice != null) mutable.value = mutable.value.copy(notice = null)
        val target = backend.targets.value.firstOrNull { it.peerId == peerId && it.paired }
        if (target == null) {
            mutable.value = HandoffUiState()
            fail(HandoffFailure.DISCONNECTED, canPlayHere = true)
            return
        }
        send(target, request)
    }

    /** Explicit "Play here", only while a fallback is offered. Runs once, then clears. */
    fun playHere() {
        val offered = (mutable.value.status as? TvHandoffStatus.CantPlay)?.canPlayHere == true
        val request = held
        if (!offered || request == null) return
        invalidate(cancelBackend = false)
        mutable.value = HandoffUiState()
        playHere(request)
    }

    /** Next action, Back, or session end. Cancels the send and drops the held request. */
    fun clear() {
        invalidate()
        mutable.value = HandoffUiState()
    }

    private fun invalidate(cancelBackend: Boolean = true) {
        if (cancelBackend) {
            currentOp?.let(backend::cancel)
            sendJob?.cancel()
        }
        sendJob = null
        playingHideJob?.cancel()
        playingHideJob = null
        currentOp = null
        terminal = false
        held = null
        startedInLocalPlayer = false
        activePeerId = null
        connectingPeerId = null
    }

    private fun send(target: TvTarget, request: SendToTvRequest) {
        lastTvName = HandoffText.safeTvName(target.name)
        activePeerId = target.peerId
        // Live TV without play grant fails immediately; never start a reconnect loop.
        if (target.ready && !target.playGranted) {
            fail(HandoffFailure.NOT_READY, canPlayHere = true)
            return
        }
        if (!target.paired) {
            fail(HandoffFailure.DISCONNECTED, canPlayHere = true)
            return
        }
        if (!target.ready) {
            connectingPeerId = target.peerId
            mutable.value = HandoffUiState(
                status = TvHandoffStatus.Sending(lastTvName),
                connecting = lastTvName,
                startedInLocalPlayer = startedInLocalPlayer,
            )
        } else {
            connectingPeerId = null
            mutable.value = HandoffUiState(
                status = TvHandoffStatus.Sending(lastTvName),
                startedInLocalPlayer = startedInLocalPlayer,
            )
        }
        val op = request.operationId
        sendJob = scope.launch {
            try {
                backend.send(target.peerId, request)
            } catch (cancel: CancellationException) {
                throw cancel // a cancelled send is never a failure
            } catch (error: Throwable) {
                // Never surface exception text: it could carry a URL. Ignore if no longer current.
                TvLinkFailureLog.log("phone-send", error)
                if (currentOp == op && !terminal) fail(HandoffFailure.NOT_READY, canPlayHere = false)
            }
        }
    }

    private fun onBackendUpdate(update: TvHandoffUpdate) {
        val op = update.operationId ?: return
        if (op != currentOp || terminal) return
        when (val status = update.status) {
            TvHandoffStatus.Idle -> return
            is TvHandoffStatus.Sending -> {
                mutable.value = HandoffUiState(
                    status = status,
                    connecting = connectingPeerId?.let { lastTvName },
                    startedInLocalPlayer = startedInLocalPlayer,
                )
            }
            is TvHandoffStatus.Playing -> finish(status, keepRequest = false)
            TvHandoffStatus.Declined -> finish(status, keepRequest = false)
            is TvHandoffStatus.CantPlay -> {
                lastTvName = HandoffText.safeTvName(status.tvName)
                finish(status, keepRequest = status.canPlayHere)
            }
        }
    }

    private fun finish(status: TvHandoffStatus, keepRequest: Boolean) {
        terminal = true
        connectingPeerId = null
        if (!keepRequest) held = null
        mutable.value = HandoffUiState(
            status = status,
            retryable = status is TvHandoffStatus.CantPlay &&
                status.failure == HandoffFailure.CONNECT_FAILED && held != null,
            startedInLocalPlayer = startedInLocalPlayer,
        )
        if (status is TvHandoffStatus.Playing) {
            val playingOp = currentOp
            playingHideJob?.cancel()
            playingHideJob = scope.launch {
                delay(playingCardMs)
                if (currentOp == playingOp && terminal && mutable.value.status is TvHandoffStatus.Playing) {
                    currentOp = null
                    terminal = false
                    connectingPeerId = null
                    held = null
                    startedInLocalPlayer = false
                    activePeerId = null
                    mutable.value = HandoffUiState()
                }
            }
        }
    }

    private fun fail(failure: HandoffFailure, canPlayHere: Boolean) {
        val status = TvHandoffStatus.CantPlay(lastTvName, failure, canPlayHere = canPlayHere && held != null)
        finish(status, keepRequest = canPlayHere && held != null)
    }
}

/**
 * Registered by P1.7a. Runs only after upstream resolved all links ([oneSource] false), so the
 * result holds every link and subtitle. isPlayer=true lets it be a default player; this class
 * never reads or changes that setting and never opens the phone player.
 */
internal class SendToTvAction(private val controller: SendToTvController) : VideoClickAction() {
    override val name = txt("Send to TV")
    override val oneSource = false
    override val isPlayer = true

    override fun shouldShow(context: Context?, video: ResultEpisode?): Boolean =
        controller.hasPairedTarget()

    override suspend fun runAction(
        context: Context?,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?,
    ) {
        controller.begin(SendToTvRequest(video, result.links, result.subs, siblings = result.siblings))
    }
}
