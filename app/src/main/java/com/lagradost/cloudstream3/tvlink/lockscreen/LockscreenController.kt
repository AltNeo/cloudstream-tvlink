package com.lagradost.cloudstream3.tvlink.lockscreen

import android.content.Context
import android.content.Intent
import android.os.Build
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneState
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** [starting] = TV name while a just-confirmed send has no TV player yet ("Starting on <TV>"). */
internal data class LockscreenModel(
    val view: PlayerRemoteView = PlayerRemoteView(),
    val waiting: Boolean = false,
    val starting: String? = null,
    /** True while upstream is still resolving links ("Finding links for <TV>"). */
    val finding: Boolean = false,
)

/**
 * Glue: view+link -> [LockscreenPolicy] -> link hold + foreground service. Every platform call is
 * injected so the decision flow is unit-testable. Starting the service never throws.
 */
internal class LockscreenController(
    private val scope: CoroutineScope,
    private val view: StateFlow<PlayerRemoteView>,
    private val phone: StateFlow<TvLinkPhoneState>,
    private val nowMs: () -> Long,
    private val setHold: (Boolean) -> Unit,
    private val startService: () -> Boolean,
    private val stopService: () -> Unit,
    /** Returns true once settled (asked, granted or not needed); false to try again later. */
    private val askNotificationPermission: () -> Boolean,
    private val keepUntilMs: () -> Long = { LockscreenKeep.untilMs },
    private val policy: LockscreenPolicy = LockscreenPolicy(),
    private val recheckMs: Long = 5_000L,
) {
    private val mutableModel = MutableStateFlow(LockscreenModel())
    /** What the service renders; the last known player while waiting for the TV. */
    val model: StateFlow<LockscreenModel> = mutableModel
    private var job: Job? = null
    private var tick: Job? = null
    private var serviceUp = false
    private var holding = false
    private var asked = false
    private var startingTv: String? = null
    private var startingUntilMs = 0L
    private var startingFinding = false

    fun start() {
        if (job != null) return
        job = scope.launch {
            combine(view, phone) { v, p -> v to p }.collect { (v, p) -> apply(v, p) }
        }
    }

    /**
     * The user confirmed "Play on TV" (app is in the foreground, so a service start is allowed).
     * Bridges the send-then-lock gap; bounded like the next-episode window. Ended by failure,
     * decline, or the live player arriving.
     */
    @Synchronized
    fun onFinding(tvName: String) {
        startingFinding = true
        beginStarting(tvName)
    }

    @Synchronized
    fun onSending(tvName: String) {
        startingFinding = false // links found
        beginStarting(tvName)
    }

    @Synchronized
    private fun beginStarting(tvName: String) {
        if (startingTv == null) startingUntilMs = nowMs() + LockscreenPolicy.MAX_GAP_MS
        startingTv = tvName
        apply(view.value, phone.value)
    }

    fun onHandoffStatus(status: com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus) {
        when (status) {
            is com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Sending ->
                onSending(status.tvName.take(64).ifBlank { "TV" })
            is com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.CantPlay,
            com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Declined -> onSendEnded()
            is com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Playing,
            com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus.Idle -> Unit
        }
    }

    /** The send failed or was cancelled (or the user dismissed): stop bridging. */
    @Synchronized
    fun onSendEnded() {
        if (startingTv == null) return
        startingTv = null
        apply(view.value, phone.value)
    }

    /** User dismissed the notification: stop the service for this player only. */
    @Synchronized
    fun onDismissed() {
        startingTv = null
        policy.dismiss(view.value)
        apply(view.value, phone.value)
    }

    /** Service is gone (system or user); allow a later retry. */
    @Synchronized
    fun onServiceStopped() {
        serviceUp = false
    }

    @Synchronized
    private fun apply(v: PlayerRemoteView, p: TvLinkPhoneState) {
        var d = policy.evaluate(v, p.status == TvLinkPhoneStatus.READY, nowMs(), keepUntilMs())
        var starting: String? = null
        if (d.wantService && !d.waiting) {
            startingTv = null // the live player arrived
        } else {
            val tv = startingTv
            if (tv != null && nowMs() > startingUntilMs) startingTv = null
            else if (tv != null) {
                starting = tv
                d = LockscreenDecision(
                    wantService = true, holdLink = true, waiting = true,
                    view = PlayerRemoteView(visible = true, active = true, tvName = tv),
                )
            }
        }
        d.view?.let { mutableModel.value = LockscreenModel(it, d.waiting, starting, starting != null && startingFinding) }
        if (d.holdLink != holding) {
            holding = d.holdLink
            setHold(holding)
        }
        if (d.wantService) {
            if (!serviceUp) serviceUp = startService()
            // Ask in context: when the TV player first goes live, not at the tap.
            if (!asked && serviceUp && !d.waiting) asked = askNotificationPermission()
            ensureTick()
        } else {
            tick?.cancel(); tick = null
            if (serviceUp) {
                serviceUp = false
                stopService()
            }
        }
    }

    // The link-gone timer needs a wake-up even when no new state arrives.
    private fun ensureTick() {
        if (tick != null) return
        tick = scope.launch {
            while (true) {
                delay(recheckMs)
                apply(view.value, phone.value)
            }
        }
    }
}

internal object LockscreenPlatform {
    /** Returns false (never throws) when the OS refuses a foreground start. */
    fun startService(context: Context): Boolean = try {
        val intent = Intent(context, TvLinkPhoneService::class.java)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        true
    } catch (error: Throwable) {
        TvLinkLog.log("lockscreen start refused error=${error.javaClass.simpleName}")
        false
    }

    fun stopService(context: Context) {
        try {
            context.stopService(Intent(context, TvLinkPhoneService::class.java))
        } catch (_: Throwable) {
        }
    }
}
