package com.lagradost.cloudstream3.tvlink.handoff

import android.content.Context
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.tvlink.BindingConsentText
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** A saved TV as the phone sees it right now. Names are display text only. */
internal data class TvTarget(
    val peerId: String,
    val name: String,
    /** Live pinned session is up and authenticated. */
    val ready: Boolean,
    /** The peer holds a `play` grant. */
    val playGranted: Boolean,
) {
    val sendable: Boolean get() = ready && playGranted
    override fun toString(): String = "TvTarget(ready=$ready, playGranted=$playGranted)"
}

/** Everything upstream resolved for one click. Never printed: contains links and headers. */
internal class SendToTvRequest(
    val episode: ResultEpisode,
    val links: List<ExtractorLink>,
    val subtitles: List<SubtitleData>,
) {
    override fun toString(): String = "SendToTvRequest(links=${links.size}, subs=${subtitles.size})"
}

internal enum class HandoffFailure {
    NOT_READY, PROFILE_LOCKED, PROFILE_MISMATCH, UNSUPPORTED, BUSY,
    REQUIRES_PHONE, DISCONNECTED, TIMEOUT, CONSENT_TIMEOUT, PHONE_PROFILE_LOCKED, NO_LINKS,
}

/** Source name and how many of its resources only play on the phone. No URLs or secrets. */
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

/**
 * The only thing the UI needs from the runtime. The backend owns profile consent and session
 * sending; the UI never approves anything. P1.7a provides the real implementation.
 */
internal interface TvLinkHandoffBackend {
    /** Paired TVs with live readiness and grants. */
    val targets: StateFlow<List<TvTarget>>

    /** Redacted status of the current handoff. */
    val status: StateFlow<TvHandoffStatus>

    /** Re-check that [peerId] is still connected with a play grant, right before sending. */
    fun isSendable(peerId: String): Boolean

    /**
     * Starts consent if needed, then sends. Suspends until the handoff is handed to the session
     * owner; progress and result arrive on [status]. Must not run on the main thread.
     */
    suspend fun send(peerId: String, request: SendToTvRequest)
}

/** Exact phone copy. Consent words are shared with [BindingConsentText]. */
internal object HandoffText {
    fun sending(tv: String) = BindingConsentText.sending(tv)
    fun playing(tv: String) = "Playing on $tv"
    fun headline(tv: String) = "Can't play on $tv"
    const val PICKER_TITLE = "Send to TV"
    const val UNAVAILABLE_ROW = "Open CloudStream on TV"
    const val PLAY_HERE = "Play here"
    const val DISMISS = "Dismiss"

    fun reason(failure: HandoffFailure, detail: String? = null): String = when (failure) {
        HandoffFailure.NOT_READY -> "Open CloudStream on TV"
        HandoffFailure.PROFILE_LOCKED, HandoffFailure.PHONE_PROFILE_LOCKED -> BindingConsentText.PIN_LOCKED
        HandoffFailure.PROFILE_MISMATCH -> {
            val profile = detail?.let { BindingConsentText.clean(it, "") }.orEmpty()
            if (profile.isEmpty()) "Switch the TV profile" else "Switch TV profile to $profile"
        }
        HandoffFailure.UNSUPPORTED -> "This link can't play on TV"
        HandoffFailure.BUSY -> "TV is busy"
        HandoffFailure.REQUIRES_PHONE -> "This source only plays on phone"
        HandoffFailure.DISCONNECTED -> "TV disconnected \u2014 play here?"
        HandoffFailure.TIMEOUT -> "TV didn't answer"
        HandoffFailure.CONSENT_TIMEOUT -> BindingConsentText.TIMED_OUT
        HandoffFailure.NO_LINKS -> "No playable links found"
    }

    /** `Only plays on phone: {source} ({count})`, source names and counts only; null when none. */
    fun dropNote(drops: List<DroppedSource>): String? {
        val parts = drops.filter { it.count > 0 }
            .map { "${BindingConsentText.clean(it.name, "Source")} (${it.count})" }
        return if (parts.isEmpty()) null else "Only plays on phone: " + parts.joinToString(", ")
    }

    /** Per-source counts from the mapper's drop report, in a stable order. */
    fun dropsOf(dropped: Map<String, WireMapperDropCounts>): List<DroppedSource> =
        dropped.filterValues { it.dropped > 0 }
            .map { (name, counts) -> DroppedSource(name, counts.dropped) }
            .sortedBy { it.name }
}

/** Choosing among several ready TVs. Unavailable rows are shown disabled. */
internal data class TvPicker(val rows: List<TvTarget>)

internal data class HandoffUiState(
    val picker: TvPicker? = null,
    val status: TvHandoffStatus = TvHandoffStatus.Idle,
) {
    val visible: Boolean get() = picker != null || status != TvHandoffStatus.Idle
}

/**
 * UI-side flow around the backend: picker, recheck after resolution, explicit local fallback.
 * Main-thread owner. The pending request is kept in memory only while a fallback can be offered
 * or a picker is open, and is dropped by [clear].
 */
internal class SendToTvController(
    private val backend: TvLinkHandoffBackend,
    private val scope: CoroutineScope,
    /** Explicit user choice only: the host plays the request on the phone. Never called automatically. */
    private val playHere: (SendToTvRequest) -> Unit,
) {
    private val mutable = MutableStateFlow(HandoffUiState())
    val state: StateFlow<HandoffUiState> = mutable

    private var pending: SendToTvRequest? = null
    private var lastTvName: String = "TV"

    init {
        scope.launch {
            backend.status.collect { status ->
                if (status != TvHandoffStatus.Idle) mutable.value = mutable.value.copy(status = status)
            }
        }
    }

    /** Whether the action should be offered now: a ready session with a play grant. */
    fun hasSendableTarget(): Boolean = backend.targets.value.any { it.sendable }

    /** Called after upstream has resolved every link. Re-reads readiness at this moment. */
    fun begin(request: SendToTvRequest) {
        mutable.value = HandoffUiState()
        pending = null
        val targets = backend.targets.value
        targets.firstOrNull()?.let { lastTvName = it.name }
        if (request.links.isEmpty()) {
            fail(HandoffFailure.NO_LINKS, null)
            return
        }
        val ready = targets.filter { it.sendable }
        when {
            ready.isEmpty() -> {
                pending = request
                fail(HandoffFailure.DISCONNECTED, request, canPlayHere = true)
            }
            ready.size == 1 -> send(ready[0], request)
            else -> {
                pending = request
                mutable.value = HandoffUiState(picker = TvPicker(targets))
            }
        }
    }

    fun choose(peerId: String) {
        val request = pending ?: return
        val target = backend.targets.value.firstOrNull { it.peerId == peerId && it.sendable }
        if (target == null) {
            mutable.value = HandoffUiState()
            fail(HandoffFailure.DISCONNECTED, request, canPlayHere = true)
            return
        }
        pending = null
        send(target, request)
    }

    /** Explicit "Play here". Runs the local fallback once, then clears. */
    fun playHere() {
        val request = pending ?: return
        pending = null
        mutable.value = HandoffUiState()
        playHere(request)
    }

    /** Next action, Back, or session end. Drops any pending request. */
    fun clear() {
        pending = null
        mutable.value = HandoffUiState()
    }

    private fun send(target: TvTarget, request: SendToTvRequest) {
        lastTvName = target.name
        // Recheck right before sending: the session can drop while links resolve or the picker is open.
        if (!backend.isSendable(target.peerId)) {
            pending = request
            fail(HandoffFailure.DISCONNECTED, request, canPlayHere = true)
            return
        }
        mutable.value = HandoffUiState(status = TvHandoffStatus.Sending(target.name))
        scope.launch {
            try {
                backend.send(target.peerId, request)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Never surface exception text: it could carry a URL.
                mutable.value = HandoffUiState(
                    status = TvHandoffStatus.CantPlay(target.name, HandoffFailure.NOT_READY),
                )
            }
        }
    }

    private fun fail(failure: HandoffFailure, request: SendToTvRequest?, canPlayHere: Boolean = false) {
        mutable.value = HandoffUiState(
            status = TvHandoffStatus.CantPlay(lastTvName, failure, canPlayHere = canPlayHere && request != null),
        )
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
        controller.hasSendableTarget()

    override suspend fun runAction(
        context: Context?,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?,
    ) {
        controller.begin(SendToTvRequest(video, result.links, result.subs))
    }
}
