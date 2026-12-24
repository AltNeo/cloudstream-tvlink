package com.lagradost.cloudstream3.tvlink

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingCore
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingText
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvHook
import com.lagradost.cloudstream3.tvlink.cw.CwPending
import com.lagradost.cloudstream3.tvlink.cw.CwPhoneResult
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingOutboundLane
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * TV Continue Watching missing-extension entry (H9). One pending request; exact correlation and
 * episode/title IDs checked at receipt, before-write and final navigation claim. All network sends
 * run on IO; every UI effect is request/generation scoped. Programmatic dialog replacement never
 * invokes user Cancel.
 */
internal object TvLinkContinueWatching : ContinueWatchingTvHook {
    private val core = ContinueWatchingCore()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val outbound = ContinueWatchingOutboundLane(
        port = { TvLink.continueWatchingPort() },
        isRequestPending = { requestId -> core.isRequestPending(requestId) },
        log = { TvLinkLog.log(it) },
    )
    private var dialog: AlertDialog? = null
    private var dialogRequestId: String? = null
    private var activityRef: WeakReference<Activity>? = null
    private var timeoutRunnable: Runnable? = null
    private var timeoutRequestId: String? = null
    private var activeRequestId: String? = null
    private var uiGeneration = 0L

    fun tryResume(activity: Activity?, card: DataStoreHelper.ResumeWatchingResult): Boolean {
        if (!TvLink.isTvRole()) return false
        if (card.isFromDownload) return false
        val host = activity ?: return false
        val port = TvLink.continueWatchingPort()
        // A new click always cancels/replaces prior pending work before choosing or showing no-phone.
        val previous = core.cancelUser(null)
        if (previous != null) {
            port?.let { _ -> sendCancelAsync(previous) }
            TvLinkLog.log("cw-tv replace=old")
        }
        cancelTimeout()
        dismissProgrammaticallyNow()
        activeRequestId = null
        uiGeneration++
        if (APIHolder.getApiFromNameNull(card.apiName) != null) return false
        if (port == null) {
            showMessageNow(host, ContinueWatchingText.NO_PHONE)
            TvLinkLog.log("cw-tv port=none")
            return true
        }
        val parentId = card.parentId ?: return false
        val episodeId = card.id ?: return false
        val type = card.type?.toWireMediaType() ?: return false
        val phone = core.selectPhone(parentId, port.livePhones())
        if (phone == null) {
            showMessageNow(host, ContinueWatchingText.NO_PHONE)
            TvLinkLog.log("cw-tv select=none")
            return true
        }
        val requestId = UUID.randomUUID().toString()
        val request = ContinueWatchingRequest(
            requestId = requestId,
            apiName = card.apiName,
            url = card.url,
            name = card.name,
            type = type,
            parentId = parentId,
            episodeId = episodeId,
            episode = card.episode ?: 0,
            season = card.season,
            positionMs = card.watchPos?.position ?: 0L,
            durationMs = card.watchPos?.duration ?: 0L,
        )
        activityRef = WeakReference(host)
        val profile = port.profileFor(phone)
        val start = core.begin(request, phone, profile, System.currentTimeMillis())
        start.replaced?.let { old ->
            sendCancelAsync(old)
            TvLinkLog.log("cw-tv replace=old")
        }
        val generation = ++uiGeneration
        activeRequestId = requestId
        showAskingNow(host, requestId, phone.name, generation)
        scheduleTimeout(requestId, generation)
        outbound.sendRequest(phone, request) {
            val cleared = core.cancelUser(requestId)
            if (cleared != null) {
                mainHandler.post {
                    if (isUiCurrent(requestId, generation)) {
                        cancelTimeout()
                        activeRequestId = null
                        showMessageNow(host, ContinueWatchingText.NO_ANSWER)
                    }
                }
            }
        }
        return true
    }

    override fun onHandoffReceipt(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
        val correlation = handoff.correlationId ?: return true
        val accepted = core.acceptHandoffReceipt(
            peerId = session.authenticatedPeerId,
            token = session.sessionToken,
            generation = session.sessionGeneration,
            handoffId = handoff.id,
            correlationId = correlation,
            headerId = handoff.header.id,
            episodeParentId = handoff.episode.parentId,
            episodeId = handoff.episode.id,
            episode = handoff.episode.episode,
            season = handoff.episode.season,
            profile = profile,
        )
        if (accepted) {
            mainHandler.post {
                if (activeRequestId == correlation) {
                    cancelTimeout()
                    dismissProgrammaticallyNow()
                }
            }
        } else {
            TvLinkLog.log("cw-handoff drop reason=stale_correlation")
        }
        return accepted
    }

    override fun onHandoffBeforeWrite(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
        val correlation = handoff.correlationId ?: return true
        val allowed = core.checkBeforeWrite(
            peerId = session.authenticatedPeerId,
            token = session.sessionToken,
            generation = session.sessionGeneration,
            handoffId = handoff.id,
            correlationId = correlation,
            headerId = handoff.header.id,
            episodeParentId = handoff.episode.parentId,
            episodeId = handoff.episode.id,
            episode = handoff.episode.episode,
            season = handoff.episode.season,
            profile = profile,
        )
        if (!allowed) TvLinkLog.log("cw-handoff drop reason=before_write_stale")
        return allowed
    }

    override fun onHandoffClaimNavigation(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
        val correlation = handoff.correlationId ?: return true
        val allowed = core.claimNavigation(
            peerId = session.authenticatedPeerId,
            token = session.sessionToken,
            generation = session.sessionGeneration,
            handoffId = handoff.id,
            correlationId = correlation,
            headerId = handoff.header.id,
            episodeParentId = handoff.episode.parentId,
            episodeId = handoff.episode.id,
            episode = handoff.episode.episode,
            season = handoff.episode.season,
            profile = profile,
        )
        if (allowed) {
            mainHandler.post {
                if (activeRequestId == correlation) {
                    cancelTimeout()
                    dismissProgrammaticallyNow()
                    activeRequestId = null
                }
            }
        } else {
            TvLinkLog.log("cw-handoff drop reason=claim_stale")
        }
        return allowed
    }

    override fun onHandoffLaunched(session: ReceiverSessionTransport, handoff: Handoff) {
        core.noteAcceptedSender(handoff.header.id, session.authenticatedPeerId)
    }

    override fun onContinueWatchingResult(session: ReceiverSessionTransport, result: ContinueWatchingResult) {
        val outcome: CwPhoneResult = core.recordResult(
            peerId = session.authenticatedPeerId,
            token = session.sessionToken,
            generation = session.sessionGeneration,
            result = result,
        ) ?: run {
            TvLinkLog.log("cw-result drop reason=stale")
            return
        }
        TvLinkLog.log("cw-result code=${outcome.code.name}")
        mainHandler.post {
            if (activeRequestId == outcome.pending.requestId) {
                cancelTimeout()
                activeRequestId = null
                val activity = activityRef?.get()
                if (activity != null) showMessageNow(activity, ContinueWatchingText.forResult(outcome.code))
                else dismissProgrammaticallyNow()
            }
        }
    }

    override fun onContinueWatchingSessionEnded(session: ReceiverSessionTransport) {
        val cleared = core.cancelForSession(
            session.authenticatedPeerId,
            session.sessionToken,
            session.sessionGeneration,
        ) ?: return
        mainHandler.post {
            if (activeRequestId == cleared.requestId) {
                cancelTimeout()
                activeRequestId = null
                val activity = activityRef?.get()
                if (activity != null) showMessageNow(activity, ContinueWatchingText.NO_ANSWER)
                else dismissProgrammaticallyNow()
            }
        }
    }

    override fun onContinueWatchingProfileChanged(session: ReceiverSessionTransport, profile: ProfileSnapshot?) {
        val cleared = core.cancelForProfile(
            session.authenticatedPeerId,
            session.sessionToken,
            session.sessionGeneration,
            profile,
        ) ?: return
        sendCancelAsync(cleared)
        mainHandler.post {
            if (activeRequestId == cleared.requestId) {
                cancelTimeout()
                activeRequestId = null
                dismissProgrammaticallyNow()
            }
        }
    }

    override fun onContinueWatchingPromptShown() {
        mainHandler.post {
            if (core.pendingHandoffBound() != null && activeRequestId != null) {
                cancelTimeout()
                dismissProgrammaticallyNow()
                TvLinkLog.log("cw-tv prompt=profile_approval")
            }
        }
    }

    private fun showAskingNow(activity: Activity, requestId: String, phoneName: String, generation: Long) {
        if (!isUiCurrent(requestId, generation)) return
        dismissProgrammaticallyNow()
        if (activity.isFinishing || activity.isDestroyed) return
        val d = AlertDialog.Builder(activity)
            .setMessage(ContinueWatchingText.asking(phoneName))
            .setCancelable(true)
            .setNegativeButton(ContinueWatchingText.CANCEL) { _, _ -> userCancel(requestId, generation) }
            .create()
        d.setCanceledOnTouchOutside(false)
        d.setOnCancelListener { userCancel(requestId, generation) }
        d.setOnShowListener { d.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus() }
        d.setOnDismissListener {
            if (dialog === d) {
                dialog = null
                dialogRequestId = null
            }
        }
        dialog = d
        dialogRequestId = requestId
        try { d.show() } catch (_: Throwable) { dialog = null; dialogRequestId = null }
    }

    private fun userCancel(requestId: String, generation: Long) {
        if (!isUiCurrent(requestId, generation)) return
        val pending = core.cancelUser(requestId)
        if (pending != null) {
            sendCancelAsync(pending)
            TvLinkLog.log("cw-tv cancel=user")
        }
        cancelTimeout()
        activeRequestId = null
        dismissProgrammaticallyNow()
    }

    private fun showMessageNow(activity: Activity, message: String) {
        dismissProgrammaticallyNow()
        if (activity.isFinishing || activity.isDestroyed) return
        val d = AlertDialog.Builder(activity)
            .setMessage(message)
            .setCancelable(true)
            .setNegativeButton(ContinueWatchingText.CANCEL) { dlg, _ -> dlg.dismiss() }
            .create()
        d.setOnShowListener { d.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus() }
        d.setOnDismissListener { if (dialog === d) { dialog = null; dialogRequestId = null } }
        dialog = d
        dialogRequestId = null
        try { d.show() } catch (_: Throwable) { dialog = null }
    }

    private fun dismissProgrammaticallyNow() {
        val d = dialog
        dialog = null
        dialogRequestId = null
        try { d?.dismiss() } catch (_: Throwable) {}
    }

    private fun scheduleTimeout(requestId: String, generation: Long) {
        cancelTimeout()
        val runnable = Runnable {
            if (!isUiCurrent(requestId, generation)) return@Runnable
            timeoutRunnable = null
            timeoutRequestId = null
            val expired = core.expire(System.currentTimeMillis()) ?: return@Runnable
            if (expired.requestId != requestId) return@Runnable
            sendCancelAsync(expired)
            activeRequestId = null
            val activity = activityRef?.get()
            if (activity != null) showMessageNow(activity, ContinueWatchingText.NO_ANSWER)
            else dismissProgrammaticallyNow()
            TvLinkLog.log("cw-tv timeout=expired")
        }
        timeoutRunnable = runnable
        timeoutRequestId = requestId
        mainHandler.postDelayed(runnable, TIMEOUT_MS)
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let(mainHandler::removeCallbacks)
        timeoutRunnable = null
        timeoutRequestId = null
    }

    private fun isUiCurrent(requestId: String, generation: Long): Boolean =
        activeRequestId == requestId && uiGeneration == generation

    private fun sendCancelAsync(pending: CwPending) {
        outbound.sendCancel(pending)
    }

    private fun com.lagradost.cloudstream3.TvType.toWireMediaType(): WireMediaType? = when (this) {
        com.lagradost.cloudstream3.TvType.Movie -> WireMediaType.Movie
        com.lagradost.cloudstream3.TvType.AnimeMovie -> WireMediaType.AnimeMovie
        com.lagradost.cloudstream3.TvType.TvSeries -> WireMediaType.TvSeries
        com.lagradost.cloudstream3.TvType.Cartoon -> WireMediaType.Cartoon
        com.lagradost.cloudstream3.TvType.Anime -> WireMediaType.Anime
        com.lagradost.cloudstream3.TvType.OVA -> WireMediaType.OVA
        com.lagradost.cloudstream3.TvType.Torrent -> WireMediaType.Torrent
        com.lagradost.cloudstream3.TvType.Documentary -> WireMediaType.Documentary
        com.lagradost.cloudstream3.TvType.AsianDrama -> WireMediaType.AsianDrama
        com.lagradost.cloudstream3.TvType.Live -> WireMediaType.Live
        com.lagradost.cloudstream3.TvType.NSFW -> WireMediaType.NSFW
        com.lagradost.cloudstream3.TvType.Others -> WireMediaType.Others
        com.lagradost.cloudstream3.TvType.Music -> WireMediaType.Music
        com.lagradost.cloudstream3.TvType.AudioBook -> WireMediaType.AudioBook
        com.lagradost.cloudstream3.TvType.CustomMedia -> WireMediaType.CustomMedia
        com.lagradost.cloudstream3.TvType.Audio -> WireMediaType.Audio
        com.lagradost.cloudstream3.TvType.Podcast -> WireMediaType.Podcast
        com.lagradost.cloudstream3.TvType.Video -> WireMediaType.Video
    }

    private const val TIMEOUT_MS = 60_000L
}
