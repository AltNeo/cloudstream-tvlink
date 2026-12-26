package com.lagradost.cloudstream3.tvlink.player

import android.os.Build
import android.os.Bundle
import androidx.preference.PreferenceManager
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLinkDeviceName
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkReceiverSessionPort
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import java.util.UUID
import java.util.WeakHashMap

/**
 * TV-side glue for the media bar: observes the one attached GeneratorPlayer, samples its state on
 * main, fans snapshots out off main and runs commands on main in arrival order after re-checking
 * the exact live session and control grant.
 */
internal fun publishVolumeCommandOutcome(
    executed: Boolean,
    logSuccess: () -> Unit,
    publishSuccess: () -> Unit,
    publishFailure: () -> Unit,
) {
    if (executed) {
        logSuccess()
        publishSuccess()
    } else {
        publishFailure()
    }
}

internal fun shouldSchedulePlayerSampling(
    playerAttached: Boolean,
    controllerAttached: Boolean,
    liveTargets: Boolean,
): Boolean = playerAttached && controllerAttached && liveTargets

internal object TvLinkPlayerBridge : TvEpisodeNavTvHook {
    private const val SAMPLE_INTERVAL_MS = 1_000L
    private const val ACTION_RESAMPLE_MS = 100L
    private const val MAX_REPORTED_MS = 3_600_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hosts = WeakHashMap<FragmentActivity, FragmentManager.FragmentLifecycleCallbacks>()
    private var episodePort: TvLinkReceiverSessionPort? = null
    @Volatile private var episodeSenderSession: ReceiverSessionTransport? = null
    private val episodeOutbound = EpisodeOutboundLane(log = { TvLinkLog.log(it) })
    private val episodeTracker = PlayerEpisodeTracker(
        nowMs = ::nowMonotonic,
        autoplayEnabled = ::autoplayNextEnabled,
        sendRequest = { request, onResult -> sendEpisodeRequest(request, onResult) },
        sendCancel = { cancel -> sendEpisodeCancel(cancel) },
        launchStaged = { handoff, peer, done ->
            val port = episodePort
            if (port == null) done(false) else port.launchStagedEpisodeHandoff(handoff, peer, done)
        },
        nativePrevious = { onMain { attachedSource?.remoteNativePrev() } },
        nativeNext = { onMain { attachedSource?.remoteNativeNext() } },
    )
    private val controller = PlayerBridgeController(
        newId = { UUID.randomUUID().toString() },
        log = { TvLinkLog.log(it) },
        episodeUi = { episodeTracker.ui.value },
    )
    private val broadcaster = PlayerSnapshotBroadcaster(log = { TvLinkLog.log(it) })

    private var attachedSource: PlayerRemotePort? = null
    private var controllerSource: PlayerRemotePort? = null
    private var attachedFragment: GeneratorPlayer? = null
    private var periodicScheduled = false

    private fun sendEpisodeRequest(request: ContinueWatchingRequest, onResult: (Boolean) -> Unit) {
        episodeOutbound.sendRequest(
            session = episodeSenderSession,
            request = request,
            isPending = episodeTracker::isRequestPending,
            onResult = onResult,
        )
    }

    private fun sendEpisodeCancel(cancel: ContinueWatchingCancel) {
        episodeOutbound.sendCancel(episodeSenderSession, cancel)
    }

    private fun localEpisodeAction(action: PlayerEpisodeAction) {
        onMain {
            if (controllerSource != attachedSource) return@onMain
            episodeTracker.onCommand(action)
            publishEpisodeState()
        }
    }

    fun attachEpisodePort(port: TvLinkReceiverSessionPort) {
        episodePort = port
        port.setEpisodeNavHook(this)
    }

    internal fun episodeUi() = episodeTracker.ui

    private fun refreshEpisodeTracker(
        source: PlayerRemotePort? = attachedSource,
        sourceAttached: Boolean = false,
    ) {
        val src = source ?: return
        val info = src.remoteEpisodeInfo()
        episodeTracker.onPlayerInfo(
            info = if (sourceAttached) info.copy(sourceAttached = true) else info,
            positionMs = src.remotePositionMs(),
            durationMs = src.remoteDurationMs(),
            playing = src.remoteIsPlaying(),
        )
    }

    private fun publishEpisodeState() {
        onMain {
            refreshEpisodeTracker()
            if (canSample()) controller.forceSnapshot()?.let(broadcaster::publish)
            schedulePeriodic()
        }
    }

    private fun canSample(): Boolean = shouldSchedulePlayerSampling(
        playerAttached = attachedSource != null,
        controllerAttached = attachedSource != null && controllerSource === attachedSource,
        liveTargets = broadcaster.hasTargets(),
    )

    private fun shouldTick(): Boolean = canSample() || episodeTracker.needsTick()

    private fun schedulePeriodic() {
        if (periodicScheduled || !shouldTick()) return
        periodicScheduled = true
        mainHandler.postDelayed(periodic, SAMPLE_INTERVAL_MS)
    }

    private fun stopSampling() {
        periodicScheduled = false
        mainHandler.removeCallbacks(periodic)
        mainHandler.removeCallbacks(afterActionResample)
    }

    private val periodic = object : Runnable {
        override fun run() {
            periodicScheduled = false
            if (!shouldTick()) return
            refreshEpisodeTracker()
            if (canSample()) controller.sample()?.let(broadcaster::publish)
            schedulePeriodic()
        }
    }

    private val afterActionResample = Runnable {
        if (canSample()) {
            refreshEpisodeTracker()
            controller.sample()?.let(broadcaster::publish)
        }
    }

    fun attachHost(activity: FragmentActivity) {
        onMain {
            val existing = synchronized(hosts) { hosts[activity] }
            if (existing != null) return@onMain
            val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: FragmentManager,
                    f: Fragment,
                    v: View,
                    savedInstanceState: Bundle?,
                ) {
                    if (f is GeneratorPlayer) attachPlayer(f)
                }

                override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                    if (f is GeneratorPlayer) detachPlayer(f)
                }

                override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
                    if (f is GeneratorPlayer) detachPlayer(f)
                }
            }
            synchronized(hosts) { hosts[activity] = callbacks }
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
            TvLinkEpisodeOverlayHost.attach(
                activity = activity,
                ui = episodeTracker.ui,
                onPlayNow = { localEpisodeAction(PlayerEpisodeAction.playNow) },
                onCancel = { localEpisodeAction(PlayerEpisodeAction.cancel) },
            )
        }
    }

    fun detachHost(activity: FragmentActivity) {
        onMain {
            val callbacks = synchronized(hosts) { hosts.remove(activity) }
            if (callbacks != null) {
                try {
                    activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks)
                } catch (_: Throwable) {
                    // Activity teardown is allowed to have already released its fragments.
                }
            }
            TvLinkEpisodeOverlayHost.detach(activity)
            attachedSource?.let { source ->
                attachedFragment?.let { TvEpisodeNavGate.unregister(it) }
                attachedFragment = null
                com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onPlayerClosed()
                episodeTracker.onPlayerClosed()
                attachedSource = null
                stopSampling()
                source.detachVolumeMonitor()
                source.attachArtworkListener(null)
                if (controllerSource === source) {
                    controllerSource = null
                    if (broadcaster.hasTargets()) {
                        controller.detach(source)?.let(broadcaster::publish)
                    } else {
                        controller.clearSource()
                    }
                }
            }
        }
    }

    fun onSessionOpened(session: ReceiverSessionTransport) {
        broadcaster.register(session) { snapshot -> session.sendPlayerSnapshot(snapshot) }
        onMain {
            if (episodeTracker.senderPeerId() == session.authenticatedPeerId) {
                episodeSenderSession = session
            }
            val source = attachedSource
            refreshEpisodeTracker(source)
            val snapshot = when {
                source == null -> {
                    val stale = controllerSource
                    if (stale != null) {
                        controllerSource = null
                        controller.detach(stale) ?: controller.idleSnapshot()
                    } else {
                        controller.idleSnapshot()
                    }
                }
                controllerSource !== source -> {
                    controllerSource = source
                    controller.attach(source, deviceTvName())
                }
                else -> controller.forceSnapshot() ?: controller.idleSnapshot()
            }
            broadcaster.publish(snapshot)
            schedulePeriodic()
        }
    }

    fun onSessionClosed(session: ReceiverSessionTransport) {
        broadcaster.unregister(session)
        onMain {
            if (!shouldTick()) stopSampling() else schedulePeriodic()
        }
    }

    fun onCommand(session: ReceiverSessionTransport, command: PlayerCommand) {
        val receivedAtMs = nowMonotonic()
        onMain {
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            if (executed) {
                val actionAtMs = nowMonotonic()
                TvLinkLog.log(
                    "player-latency stage=tv-receive-to-action action=${command.action.name} " +
                        "ms=${boundedMs(actionAtMs - receivedAtMs)} result=ok",
                )
                publishAfterAction()
            }
        }
    }

    fun onOptionCommand(session: ReceiverSessionTransport, command: PlayerOptionCommand) {
        val receivedAtMs = nowMonotonic()
        onMain {
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeOptionCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            if (executed) {
                val actionAtMs = nowMonotonic()
                TvLinkLog.log(
                    "player-latency stage=tv-receive-to-option group=${command.group.name} " +
                        "ms=${boundedMs(actionAtMs - receivedAtMs)} result=ok",
                )
                publishAfterAction()
            }
        }
    }

    fun onVolumeCommand(session: ReceiverSessionTransport, command: PlayerVolumeCommand) {
        val receivedAtMs = nowMonotonic()
        onMain {
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeVolumeCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            publishVolumeCommandOutcome(
                executed = executed,
                logSuccess = {
                    val actionAtMs = nowMonotonic()
                    TvLinkLog.log(
                        "player-latency stage=tv-receive-to-volume " +
                            "ms=${boundedMs(actionAtMs - receivedAtMs)} result=ok",
                    )
                },
                publishSuccess = { publishAfterAction() },
                // A failed set/readback latches volume unavailable; publish the current
                // authoritative snapshot now (no resample/latency log) so the phone hides
                // the slider promptly.
                publishFailure = {
                    if (canSample()) controller.forceSnapshot()?.let(broadcaster::publish)
                },
            )
        }
    }

    fun onEpisodeCommand(session: ReceiverSessionTransport, command: PlayerEpisodeCommand) {
        val receivedAtMs = nowMonotonic()
        onMain {
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeEpisodeCommand(
                command = command,
                authorized = { session.isLive() && session.authorizeControl() },
                action = {
                    episodeTracker.onCommand(command.action)
                    true
                },
            )
            if (executed) {
                val actionAtMs = nowMonotonic()
                TvLinkLog.log(
                    "player-latency stage=tv-receive-to-episode action=${command.action.name} " +
                        "ms=${boundedMs(actionAtMs - receivedAtMs)} result=ok",
                )
                refreshEpisodeTracker()
                publishAfterAction()
            }
        }
    }

    override fun onEpisodeHandoffLaunched(session: ReceiverSessionTransport, handoff: Handoff) {
        episodeSenderSession = session
        episodeTracker.onHandoffLaunched(session.authenticatedPeerId, handoff)
        val src = attachedSource
        if (src != null && src.remoteEpisodeInfo().isPhoneSent) {
            publishEpisodeState()
        } else {
            onMain { schedulePeriodic() }
        }
    }

    override fun onEpisodePrefetchedHandoff(session: ReceiverSessionTransport, handoff: Handoff): Boolean {
        val staged = episodeTracker.onHandoffReceipt(session.authenticatedPeerId, handoff)
        if (staged) publishEpisodeState()
        return staged
    }

    override fun onEpisodeContinueWatchingResult(session: ReceiverSessionTransport, result: ContinueWatchingResult) {
        episodeTracker.onContinueWatchingResult(session.authenticatedPeerId, result)
        publishEpisodeState()
    }

    override fun onEpisodeProfileChanged(session: ReceiverSessionTransport, profile: ProfileSnapshot?) {
        episodeTracker.onProfileChanged()
        publishEpisodeState()
    }

    private fun publishAfterAction() {
        if (!canSample()) return
        refreshEpisodeTracker()
        controller.forceSnapshot()?.let(broadcaster::publish)
        mainHandler.removeCallbacks(afterActionResample)
        mainHandler.postDelayed(afterActionResample, ACTION_RESAMPLE_MS)
    }

    private fun attachPlayer(fragment: GeneratorPlayer) {
        val source = fragment.remotePort
        if (attachedSource === source) return
        attachedSource?.let { previous ->
            attachedFragment?.let { TvEpisodeNavGate.unregister(it) }
            previous.detachVolumeMonitor()
            previous.attachArtworkListener(null)
            if (controllerSource === previous) {
                controllerSource = null
                if (broadcaster.hasTargets()) {
                    controller.detach(previous)?.let(broadcaster::publish)
                } else {
                    controller.clearSource()
                }
            }
        }
        attachedSource = source
        attachedFragment = fragment
        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onPlayerActive(fragment.remoteDisplay().third)
        TvEpisodeNavGate.register(fragment, episodeTracker) { onMain { schedulePeriodic() } }
        refreshEpisodeTracker(source, sourceAttached = true)
        source.attachVolumeMonitor {
            onMain {
                if (canSample() && controllerSource === source) {
                    refreshEpisodeTracker(source)
                    controller.forceSnapshot()?.let(broadcaster::publish)
                }
            }
        }
        source.attachArtworkListener {
            onMain {
                if (canSample() && controllerSource === source) {
                    refreshEpisodeTracker(source)
                    controller.sample()?.let(broadcaster::publish)
                }
            }
        }
        if (broadcaster.hasTargets()) {
            controllerSource = source
            val snapshot = controller.attach(source, deviceTvName())
            broadcaster.publish(snapshot)
            schedulePeriodic()
        }
    }

    private fun detachPlayer(fragment: GeneratorPlayer) {
        val source = fragment.remotePort
        if (attachedSource !== source) return
        attachedSource = null
        attachedFragment?.let { TvEpisodeNavGate.unregister(it) }
        attachedFragment = null
        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onPlayerClosed()
        episodeTracker.onPlayerClosed()
        stopSampling()
        source.detachVolumeMonitor()
        source.attachArtworkListener(null)
        if (controllerSource === source) {
            controllerSource = null
            if (broadcaster.hasTargets()) {
                controller.detach(source)?.let(broadcaster::publish)
            } else {
                controller.clearSource()
            }
        }
    }

    private fun nowMonotonic(): Long = System.nanoTime() / 1_000_000L

    private fun boundedMs(value: Long): Long = value.coerceIn(0L, MAX_REPORTED_MS)

    private fun deviceTvName(): String =
        TvLinkDeviceName.cleanOrNull(Build.MODEL, PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES) ?: "TV"

    private fun autoplayNextEnabled(): Boolean = try {
        val context = CloudStreamApp.context ?: return true
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(context.getString(R.string.autoplay_next_key), true)
    } catch (_: Throwable) {
        true
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}
