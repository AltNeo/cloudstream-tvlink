package com.lagradost.cloudstream3.tvlink.player

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLinkDeviceName
import com.lagradost.cloudstream3.tvlink.TvLinkLog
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

internal object TvLinkPlayerBridge {
    private const val SAMPLE_INTERVAL_MS = 1_000L
    private const val ACTION_RESAMPLE_MS = 100L
    private const val MAX_REPORTED_MS = 3_600_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hosts = WeakHashMap<FragmentActivity, FragmentManager.FragmentLifecycleCallbacks>()
    private val controller = PlayerBridgeController(
        newId = { UUID.randomUUID().toString() },
        log = { TvLinkLog.log(it) },
    )
    private val broadcaster = PlayerSnapshotBroadcaster(log = { TvLinkLog.log(it) })

    private var attachedSource: PlayerRemotePort? = null
    private var controllerSource: PlayerRemotePort? = null
    private var periodicScheduled = false

    private fun canSample(): Boolean = shouldSchedulePlayerSampling(
        playerAttached = attachedSource != null,
        controllerAttached = attachedSource != null && controllerSource === attachedSource,
        liveTargets = broadcaster.hasTargets(),
    )

    private fun schedulePeriodic() {
        if (periodicScheduled || !canSample()) return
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
            if (!canSample()) return
            controller.sample()?.let(broadcaster::publish)
            schedulePeriodic()
        }
    }

    private val afterActionResample = Runnable {
        if (canSample()) {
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
            attachedSource?.let { source ->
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
            val source = attachedSource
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
            if (!broadcaster.hasTargets()) stopSampling()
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

    private fun publishAfterAction() {
        if (!canSample()) return
        controller.forceSnapshot()?.let(broadcaster::publish)
        mainHandler.removeCallbacks(afterActionResample)
        mainHandler.postDelayed(afterActionResample, ACTION_RESAMPLE_MS)
    }

    private fun attachPlayer(fragment: GeneratorPlayer) {
        val source = fragment.remotePort
        if (attachedSource === source) return
        attachedSource?.let { previous ->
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
        source.attachVolumeMonitor {
            onMain {
                if (canSample() && controllerSource === source) {
                    controller.forceSnapshot()?.let(broadcaster::publish)
                }
            }
        }
        source.attachArtworkListener {
            onMain {
                if (canSample() && controllerSource === source) {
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

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}
