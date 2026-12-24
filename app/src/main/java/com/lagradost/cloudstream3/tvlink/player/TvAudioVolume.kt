package com.lagradost.cloudstream3.tvlink.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume

/** Small injectable AudioManager seam so capability/readback policy is unit-testable. */
internal interface AudioVolumeBackend {
    fun isVolumeFixed(): Boolean
    fun minLevel(): Int
    fun maxLevel(): Int
    fun currentLevel(): Int
    fun setLevel(level: Int)
    /** Available output devices only; not a claim about the currently active route. */
    fun availableOutputsFingerprint(): String
}

/**
 * Verified-volume capability gate for STREAM_MUSIC. Capability/policy is re-read on every
 * read/set; a same-level set/readback probe verifies writability (no audible level change);
 * every actual change requires exact readback. Route callbacks/fingerprint changes invalidate
 * the cached verification so stale speaker capability is never reused for HDMI/CEC.
 */
internal class TvAudioVolumePolicy(
    private val backend: AudioVolumeBackend,
) {
    private var verified = false
    private var readbackFailed = false
    private var outputsFingerprint: String? = null

    fun invalidate() {
        verified = false
        readbackFailed = false
        outputsFingerprint = null
    }

    fun read(): PlayerVolume? {
        val fixed = try {
            backend.isVolumeFixed()
        } catch (_: Throwable) {
            invalidate()
            return null
        }
        if (fixed) {
            invalidate()
            return null
        }
        val min = try {
            backend.minLevel()
        } catch (_: Throwable) {
            invalidate()
            return null
        }
        val max = try {
            backend.maxLevel()
        } catch (_: Throwable) {
            invalidate()
            return null
        }
        if (min < 0 || max <= min || max > PlayerRemoteLimits.MAX_VOLUME_LEVEL) {
            invalidate()
            return null
        }
        val level = try {
            backend.currentLevel()
        } catch (_: Throwable) {
            invalidate()
            return null
        }
        if (level !in min..max) {
            invalidate()
            return null
        }
        val fingerprint = try {
            backend.availableOutputsFingerprint()
        } catch (_: Throwable) {
            invalidate()
            return null
        }
        if (fingerprint != outputsFingerprint) {
            outputsFingerprint = fingerprint
            verified = false
            readbackFailed = false
        }
        if (readbackFailed) return null
        if (!verified) {
            if (!probeCurrentLevel(min, max)) {
                readbackFailed = true
                verified = false
                return null
            }
            verified = true
            val fresh = try {
                backend.currentLevel()
            } catch (_: Throwable) {
                readbackFailed = true
                verified = false
                return null
            }
            if (fresh !in min..max) {
                verified = false
                return null
            }
            return PlayerVolume(min = min, level = fresh, max = max)
        }
        return PlayerVolume(min = min, level = level, max = max)
    }

    fun set(level: Int): Boolean {
        // Re-evaluate fixed/bounds/readback capability on the current route before accepting.
        val before = read() ?: return false
        if (level !in before.min..before.max) return false
        if (level == before.level) return true
        return try {
            backend.setLevel(level)
            if (backend.currentLevel() != level) {
                markReadbackFailed()
                return false
            }
            val after = try {
                backend.availableOutputsFingerprint()
            } catch (_: Throwable) {
                markReadbackFailed()
                return false
            }
            if (after != outputsFingerprint) {
                outputsFingerprint = after
                verified = false
                readbackFailed = false
            } else {
                verified = true
            }
            true
        } catch (_: Throwable) {
            markReadbackFailed()
            false
        }
    }

    private fun markReadbackFailed() {
        verified = false
        readbackFailed = true
    }

    /** Same-level set/readback proves only the current level/route; never changes volume audibly. */
    private fun probeCurrentLevel(min: Int, max: Int): Boolean = try {
        val current = backend.currentLevel()
        if (current !in min..max) {
            false
        } else {
            backend.setLevel(current)
            backend.currentLevel() == current
        }
    } catch (_: Throwable) {
        false
    }
}

internal class AndroidAudioVolumeBackend(context: Context) : AudioVolumeBackend {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun manager(): AudioManager =
        audioManager ?: throw IllegalStateException("AudioManager unavailable")

    override fun isVolumeFixed(): Boolean = manager().isVolumeFixed

    override fun minLevel(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager().getStreamMinVolume(AudioManager.STREAM_MUSIC)
        } else {
            0
        }

    override fun maxLevel(): Int = manager().getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    override fun currentLevel(): Int = manager().getStreamVolume(AudioManager.STREAM_MUSIC)

    override fun setLevel(level: Int) {
        manager().setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
    }

    override fun availableOutputsFingerprint(): String {
        val devices = manager().getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.map { "${it.id}:${it.type}" }.sorted().joinToString(",")
    }
}

/**
 * One live player's AudioManager owner. Route callbacks/broadcasts conservatively invalidate
 * verification and request a fresh snapshot; all AudioManager policy calls run serialized on
 * the main thread without holding locks or callbacks during calls. [close] unregisters once.
 */
internal class TvAudioVolumeMonitor(
    context: Context,
    private val onChanged: () -> Unit,
    private val backend: AudioVolumeBackend = AndroidAudioVolumeBackend(context),
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val policy = TvAudioVolumePolicy(backend)
    private var active = false

    private val routeCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            invalidateRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            invalidateRoute()
        }
    }

    private val routeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            invalidateRoute()
        }
    }

    fun start() {
        if (active) return
        active = true
        try {
            audioManager?.registerAudioDeviceCallback(routeCallback, handler)
        } catch (_: Throwable) {
        }
        try {
            val filter = IntentFilter().apply {
                addAction(AudioManager.ACTION_HDMI_AUDIO_PLUG)
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(routeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(routeReceiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    fun readVolume(): PlayerVolume? = if (active) policy.read() else null

    fun setVolume(level: Int): Boolean = active && policy.set(level)

    override fun close() {
        if (!active) return
        active = false
        policy.invalidate()
        try {
            audioManager?.unregisterAudioDeviceCallback(routeCallback)
        } catch (_: Throwable) {
        }
        try {
            appContext.unregisterReceiver(routeReceiver)
        } catch (_: Throwable) {
        }
    }

    private fun invalidateRoute() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (active) {
                policy.invalidate()
                onChanged()
            }
        } else {
            handler.post {
                if (active) {
                    policy.invalidate()
                    onChanged()
                }
            }
        }
    }
}
