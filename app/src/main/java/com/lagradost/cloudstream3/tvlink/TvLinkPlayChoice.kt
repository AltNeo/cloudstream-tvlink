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

internal fun tvLinkConnectedPlayTargets(targets: List<TvTarget>): List<TvTarget> =
    targets.filter { it.paired && it.ready && it.playGranted }

internal fun tvLinkPlayChoiceExitLog(reason: String, paired: Int, ready: Int, granted: Int): String =
    "playchoice step=exit reason=$reason paired=$paired ready=$ready granted=$granted"

internal fun tvLinkPlayChoiceExitLog(reason: String, targets: List<TvTarget>): String =
    tvLinkPlayChoiceExitLog(
        reason,
        targets.count { it.paired },
        targets.count { it.ready },
        targets.count { it.playGranted },
    )

/** Shared connected-target gate for Play entry points; never true for TV role and never throws. */
internal fun tvLinkPlayChoiceHasTarget(
    tvRole: Boolean,
    connectedTargets: () -> List<TvTarget>,
): Boolean {
    if (tvRole) return false
    return try {
        tvLinkConnectedPlayTargets(connectedTargets()).isNotEmpty()
    } catch (_: Throwable) {
        false
    }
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
    /** Lock-screen bridge: link search started for this TV / ended without a send. */
    private val onFinding: (String) -> Unit = {},
    private val onFindingEnded: () -> Unit = {},
    private val log: (String, Throwable) -> Unit = { op, e ->
        TvLinkLog.log("op=$op class=${e.javaClass.simpleName}")
    },
    private val exitLog: (String, Int, Int, Int) -> Unit = { reason, paired, ready, granted ->
        TvLinkLog.log(tvLinkPlayChoiceExitLog(reason, paired, ready, granted))
    },
) {
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (error: Throwable) { log("play-choice-lockscreen", error) }
    }

    fun intercept(
        episode: ResultEpisode,
        dispatch: (Int) -> Unit,
        resolve: (String, (String, LinkLoadingResult) -> Unit) -> Unit,
        show: (List<TvTarget>, (TvLinkPlayOutcome) -> Unit) -> Unit,
    ): Boolean {
        fun exit(reason: String, targets: List<TvTarget>) {
            exitLog(
                reason,
                targets.count { it.paired },
                targets.count { it.ready },
                targets.count { it.playGranted },
            )
        }
        val rawTargets = try {
            connectedTargets()
        } catch (error: Throwable) {
            log("play-choice-targets", error)
            exit("targets-error", emptyList())
            return false
        }
        val available = try {
            launcherAvailable()
        } catch (error: Throwable) {
            log("play-choice-targets", error)
            exit("targets-error", rawTargets)
            return false
        }
        if (!available) {
            exit("launcher-unavailable", rawTargets)
            return false
        }
        val targets = tvLinkConnectedPlayTargets(rawTargets)
        if (targets.isEmpty()) {
            exit("no-connected-target", rawTargets)
            return false
        }
        val completed = AtomicBoolean(false)
        fun fallbackPhone() {
            safe { onFindingEnded() }
            try { dispatch(phoneAction()) } catch (error: Throwable) { log("play-choice-fallback", error) }
        }
        fun finish(outcome: TvLinkPlayOutcome) {
            if (!completed.compareAndSet(false, true)) return
            try {
                when (outcome) {
                    is TvLinkPlayOutcome.Tv -> {
                        val selectedPeer = outcome.peerId
                        safe { onFinding(outcome.name) }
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
                                    val request = SendToTvRequest(episode, links.links, links.subs, siblings = links.siblings)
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
                    TvLinkPlayOutcome.Cancelled -> safe { onFindingEnded() }
                }
            } catch (error: Throwable) {
                log("play-choice-outcome", error)
                fallbackPhone()
            }
        }
        return try {
            show(targets, ::finish)
            exit("shown", rawTargets)
            true
        } catch (error: Throwable) {
            log("play-choice-show", error)
            exit("show-failed", rawTargets)
            completed.get()
        }
    }
}

/** Sanitized bounded labels; one row per connected TV plus the phone row. */
internal fun tvLinkPlayChoiceLabels(targets: List<TvTarget>): List<String> =
    targets.map { "Play on ${HandoffText.safeTvName(it.name)}" } + "Play on this phone"

/** Production H7/H8 hook called from approved ResultModel/Phone result entry points only. */
internal object TvLinkPlayChoice {
    /** Never true on TV role; never throws. Shared by Resume and autostart dispatch entries. */
    fun hasConnectedTarget(): Boolean = try {
        tvLinkPlayChoiceHasTarget(TvLink.isTvRole()) {
            if (!TvLinkHandoffHost.hasPhoneController()) {
                emptyList()
            } else {
                TvLink.currentHandoffBackend()?.targets?.value.orEmpty()
            }
        }
    } catch (_: Throwable) {
        false
    }

    private fun currentTargets(): List<TvTarget> = try {
        TvLink.currentHandoffBackend()?.targets?.value.orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    private fun logExit(reason: String, targets: List<TvTarget>) {
        TvLinkLog.log(tvLinkPlayChoiceExitLog(reason, targets))
    }

    fun intercept(
        context: Context,
        episode: ResultEpisode,
        dispatch: (Int) -> Unit,
        resolve: (String, (String, LinkLoadingResult) -> Unit) -> Unit,
    ): Boolean {
        if (TvLink.isTvRole()) {
            logExit("tv-role", currentTargets())
            return false
        }
        if (context !is Activity) {
            logExit("not-activity", currentTargets())
            return false
        }
        val coordinator = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { TvLinkHandoffHost.hasPhoneController() && TvLink.currentHandoffBackend() != null },
            connectedTargets = { TvLink.currentHandoffBackend()?.targets?.value.orEmpty() },
            sendToPeer = { peerId, request -> TvLinkHandoffHost.startPlayChoice(peerId, request) },
            phoneAction = { EpisodeAdapter.getPlayerAction(context) },
            onFinding = { TvLink.lockscreenFinding(it) },
            onFindingEnded = { TvLink.lockscreenFindingEnded() },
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
