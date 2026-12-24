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

    private val periodic = object : Runnable {
        override fun run() {
            if (attachedSource == null) return
            val snapshot = controller.sample()
            if (snapshot != null) broadcaster.publish(snapshot)
            mainHandler.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    private val afterActionResample = Runnable {
        if (attachedSource != null) {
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
                mainHandler.removeCallbacks(periodic)
                mainHandler.removeCallbacks(afterActionResample)
                controller.detach(source)?.let(broadcaster::publish)
            }
        }
    }

    fun onSessionOpened(session: ReceiverSessionTransport) {
        broadcaster.register(session) { snapshot -> session.sendPlayerSnapshot(snapshot) }
        onMain {
            val snapshot = controller.forceSnapshot() ?: controller.idleSnapshot()
            broadcaster.publish(snapshot)
        }
    }

    fun onSessionClosed(session: ReceiverSessionTransport) {
        broadcaster.unregister(session)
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

    private fun publishAfterAction() {
        controller.forceSnapshot()?.let(broadcaster::publish)
        mainHandler.removeCallbacks(afterActionResample)
        mainHandler.postDelayed(afterActionResample, ACTION_RESAMPLE_MS)
    }

    private fun attachPlayer(fragment: GeneratorPlayer) {
        val source = fragment.remotePort
        if (attachedSource === source) return
        attachedSource?.let { previous ->
            controller.detach(previous)
        }
        attachedSource = source
        val snapshot = controller.attach(source, deviceTvName())
        broadcaster.publish(snapshot)
        mainHandler.removeCallbacks(periodic)
        mainHandler.removeCallbacks(afterActionResample)
        mainHandler.postDelayed(periodic, SAMPLE_INTERVAL_MS)
    }

    private fun detachPlayer(fragment: GeneratorPlayer) {
        val source = fragment.remotePort
        if (attachedSource !== source) return
        attachedSource = null
        mainHandler.removeCallbacks(periodic)
        mainHandler.removeCallbacks(afterActionResample)
        controller.detach(source)?.let(broadcaster::publish)
    }

    private fun nowMonotonic(): Long = System.nanoTime() / 1_000_000L

    private fun boundedMs(value: Long): Long = value.coerceIn(0L, MAX_REPORTED_MS)

    private fun deviceTvName(): String =
        TvLinkDeviceName.cleanOrNull(Build.MODEL, PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES) ?: "TV"

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}
