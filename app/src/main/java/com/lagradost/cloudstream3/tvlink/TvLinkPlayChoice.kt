package com.lagradost.cloudstream3.tvlink

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.tvlink.handoff.HandoffText
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.ui.result.EpisodeAdapter
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import java.util.concurrent.atomic.AtomicBoolean

/** Typed, immutable per-click outcome of the connected-play choice. */
internal sealed interface TvLinkPlayOutcome {
    data class Tv(val peerId: String, val name: String) : TvLinkPlayOutcome
    data object Phone : TvLinkPlayOutcome
    data object Cancelled : TvLinkPlayOutcome
}

/**
 * Pure chooser coordinator. A TV outcome binds the selected peer for this click only; resolve
 * returns that exact peer/request to the actor send path. Concurrent clicks have separate sessions.
 */
internal class TvLinkPlayChoiceCoordinator(
    private val launcherAvailable: () -> Boolean,
    private val connectedTargets: () -> List<TvTarget>,
    private val sendToPeer: (String, SendToTvRequest) -> Boolean,
    private val phoneAction: () -> Int,
    private val log: (String, Throwable) -> Unit = { op, e ->
        TvLinkLog.log("op=$op class=${e.javaClass.simpleName}")
    },
) {
    fun intercept(
        episode: ResultEpisode,
        dispatch: (Int) -> Unit,
        resolve: (String, (String, LinkLoadingResult) -> Unit) -> Unit,
        show: (List<TvTarget>, (TvLinkPlayOutcome) -> Unit) -> Unit,
    ): Boolean {
        val targets = try {
            if (!launcherAvailable()) return false
            connectedTargets().filter { it.paired && it.ready && it.playGranted }
        } catch (error: Throwable) {
            log("play-choice-targets", error)
            return false
        }
        if (targets.isEmpty()) return false
        val completed = AtomicBoolean(false)
        fun fallbackPhone() {
            try { dispatch(phoneAction()) } catch (error: Throwable) { log("play-choice-fallback", error) }
        }
        fun finish(outcome: TvLinkPlayOutcome) {
            if (!completed.compareAndSet(false, true)) return
            try {
                when (outcome) {
                    is TvLinkPlayOutcome.Tv -> {
                        val selectedPeer = outcome.peerId
                        val resolved = AtomicBoolean(false)
                        try {
                            resolve(selectedPeer) { returnedPeer, links ->
                                if (!resolved.compareAndSet(false, true)) return@resolve
                                try {
                                    if (returnedPeer != selectedPeer) {
                                        log("play-choice-peer-mismatch", IllegalStateException())
                                        fallbackPhone()
                                        return@resolve
                                    }
                                    val request = SendToTvRequest(episode, links.links, links.subs)
                                    if (!sendToPeer(selectedPeer, request)) fallbackPhone()
                                } catch (error: Throwable) {
                                    log("play-choice-resolve", error)
                                    fallbackPhone()
                                }
                            }
                        } catch (error: Throwable) {
                            log("play-choice-resolve", error)
                            if (resolved.compareAndSet(false, true)) fallbackPhone()
                        }
                    }
                    TvLinkPlayOutcome.Phone -> fallbackPhone()
                    TvLinkPlayOutcome.Cancelled -> Unit
                }
            } catch (error: Throwable) {
                log("play-choice-outcome", error)
                fallbackPhone()
            }
        }
        return try {
            show(targets, ::finish)
            true
        } catch (error: Throwable) {
            log("play-choice-show", error)
            completed.get()
        }
    }
}

/** Sanitized bounded labels; one row per connected TV plus the phone row. */
internal fun tvLinkPlayChoiceLabels(targets: List<TvTarget>): List<String> =
    targets.map { "Play on ${HandoffText.safeTvName(it.name)}" } + "Play on this phone"

/** Production H7 hook called from the single approved else branch in ResultViewModel2. */
internal object TvLinkPlayChoice {
    fun intercept(
        context: Context,
        episode: ResultEpisode,
        dispatch: (Int) -> Unit,
        resolve: (String, (String, LinkLoadingResult) -> Unit) -> Unit,
    ): Boolean {
        if (TvLink.isTvRole() || context !is Activity) return false
        val coordinator = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { TvLinkHandoffHost.hasPhoneController() && TvLink.currentHandoffBackend() != null },
            connectedTargets = { TvLink.currentHandoffBackend()?.targets?.value.orEmpty() },
            sendToPeer = { peerId, request -> TvLinkHandoffHost.startPlayChoice(peerId, request) },
            phoneAction = { EpisodeAdapter.getPlayerAction(context) },
        )
        return coordinator.intercept(episode, dispatch, resolve) { targets, finish ->
            val labels = tvLinkPlayChoiceLabels(targets)
            val dialog = android.app.AlertDialog.Builder(context)
                .setTitle("Play on")
                .setItems(labels.toTypedArray()) { d, which ->
                    if (which in targets.indices) {
                        val target = targets[which]
                        finish(TvLinkPlayOutcome.Tv(target.peerId, target.name))
                    } else {
                        finish(TvLinkPlayOutcome.Phone)
                    }
                    d.dismiss()
                }
                .setNegativeButton(BindingConsentText.CANCEL) { d, _ ->
                    finish(TvLinkPlayOutcome.Cancelled)
                    d.dismiss()
                }
                .setOnCancelListener { finish(TvLinkPlayOutcome.Cancelled) }
                .create()
            dialog.setOnDismissListener {
                // Back/outside dismiss is a pure cancelled no-op (atomic guard ignores post-choice dismiss).
                if (!dialog.isShowing) finish(TvLinkPlayOutcome.Cancelled)
            }
            dialog.show()
        }
    }
}
