package com.lagradost.cloudstream3.tvlink.lockscreen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.view.KeyEvent
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream3.tvlink.TvLink
import com.lagradost.cloudstream3.tvlink.TvLinkLocalPlayer
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Phone lock-screen player for an active TV session. Foreground service (mediaPlayback) so the
 * link and the media controls survive lock/background. Dismissing only stops this service.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvLinkPhoneService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var session: MediaSession? = null
    private var provider: VolumeProvider? = null
    private var providerRange = -1
    private var artKey: Int = 0
    private var art: Bitmap? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var foregroundOk = false
    private val gate = LockscreenRenderGate()
    private val volumes = LockscreenVolumeTracker()
    private var lastModel: LockscreenModel? = null

    override fun onCreate() {
        super.onCreate()
        if (!localBusy()) createSession()
        val model = TvLink.lockscreenModel().value
        foregroundOk = startAsForeground(buildNotification(model, null))
        if (!foregroundOk) {
            stopSelf()
            return
        }
        registerNetwork()
        scope.launch {
            // Re-evaluate local music / Cast regularly, not only on state changes.
            while (true) {
                delay(15_000L)
                render(TvLink.lockscreenModel().value)
            }
        }
        scope.launch {
            TvLinkLocalPlayer.open.collect { render(TvLink.lockscreenModel().value) }
        }
        job = scope.launch {
            val navs = TvLinkEpisodeNavRegistry.navFlow.flatMapLatest { n -> n.version.map { n } }
            combine(TvLink.lockscreenModel(), navs) { m, _ -> m }.collect { render(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISMISS -> {
                TvLink.onLockscreenDismissed()
                stopSelf()
            }
            Intent.ACTION_MEDIA_BUTTON -> handleMediaButtonIntent(intent)
            else -> intent?.action?.let { handle(it) }
        }
        return START_NOT_STICKY
    }

    private fun handleMediaButtonIntent(intent: Intent) {
        if (localBusy()) return
        val event = keyEventFrom(intent) ?: return
        val playing = TvLink.lockscreenModel().value.view.playing
        val action = MediaButtonPolicy.actionFor(event.keyCode, event.action, event.repeatCount, playing) ?: return
        handle(action)
    }

    private fun keyEventFrom(intent: Intent): KeyEvent? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? KeyEvent
        }
    } catch (_: Throwable) {
        null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not kill the link while the TV is playing.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        unregisterNetwork()
        try { session?.release() } catch (_: Throwable) {}
        session = null
        TvLink.onLockscreenServiceStopped()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
            if (!localBusy()) {
                val event = keyEventFrom(mediaButtonEvent)
                if (event != null) {
                    val playing = TvLink.lockscreenModel().value.view.playing
                    val action = MediaButtonPolicy.actionFor(event.keyCode, event.action, event.repeatCount, playing)
                    if (action != null) {
                        handle(action)
                        return true
                    }
                }
            }
            return super.onMediaButtonEvent(mediaButtonEvent)
        }

        override fun onPlay() = handle(ACTION_PLAY)
        override fun onPause() = handle(ACTION_PAUSE)
        override fun onSkipToNext() = handle(ACTION_NEXT)
        override fun onSkipToPrevious() = handle(ACTION_PREV)
        override fun onSeekTo(pos: Long) = seekAbsolute(pos)
        override fun onCustomAction(action: String, extras: android.os.Bundle?) = handle(action)
    }

    private fun handle(action: String) {
        val model = TvLink.lockscreenModel().value
        if (model.waiting) return // controls are disabled while waiting for the TV
        val view = model.view
        when (action) {
            ACTION_PLAY -> TvLink.sendPhonePlayerAction(PlayerAction.play)
            ACTION_PAUSE -> TvLink.sendPhonePlayerAction(PlayerAction.pause)
            ACTION_BACK -> seekAbsolute(view.positionMs - SEEK_STEP_MS)
            ACTION_FWD -> seekAbsolute(view.positionMs + SEEK_STEP_MS)
            ACTION_PREV -> TvLinkEpisodeNavRegistry.nav.takeIf { it.hasPrevious() }?.previous()
            ACTION_NEXT -> TvLinkEpisodeNavRegistry.nav.takeIf { it.hasNext() }?.next()
        }
    }

    private fun seekAbsolute(target: Long) {
        val model = TvLink.lockscreenModel().value
        if (model.waiting) return
        val view = model.view
        val clamped = PlayerRemoteSeek.clamp(target.coerceAtLeast(0L), view.durationMs) ?: return
        gate.noteSeek()
        TvLink.sendPhonePlayerAction(PlayerAction.seekTo, clamped)
    }

    private fun localBusy(): Boolean = LockscreenMediaPolicy.blocked(
        localPlayerOpen = TvLinkLocalPlayer.isOpen,
        localMusicActive = (getSystemService(AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true,
        castActive = TvLink.castActive(),
    )

    private fun mediaButtonReceiverIntent(): PendingIntent {
        val intent = Intent(this, TvLinkPhoneService::class.java)
            .setAction(Intent.ACTION_MEDIA_BUTTON)
        return PendingIntent.getService(this, MEDIA_BUTTON_REQUEST_CODE, intent, PI_FLAGS)
    }

    private fun createSession() {
        if (session != null) return
        try {
            session = MediaSession(this, "TvLinkRemote").apply {
                setCallback(callback)
                setFlags(MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS or MediaSession.FLAG_HANDLES_MEDIA_BUTTONS)
                setMediaButtonReceiver(mediaButtonReceiverIntent())
                val current = lastModel ?: TvLink.lockscreenModel().value
                setPlaybackState(
                    playbackState(
                        LockscreenPlayback.from(
                            current.view,
                            TvLinkEpisodeNavRegistry.nav,
                            current.waiting,
                        ),
                    ),
                )
                isActive = true
            }
        } catch (error: Throwable) {
            TvLinkLog.log("lockscreen session error=${error.javaClass.simpleName}")
        }
    }

    /** Local player or Cast active: give media keys back to them; keep only the service notification. */
    private fun releaseSession() {
        try { session?.release() } catch (_: Throwable) {}
        session = null
        provider = null
        providerRange = -1
    }

    private fun render(model: LockscreenModel) {
        lastModel = model
        val view = model.view
        val busy = localBusy()
        if (busy) releaseSession() else createSession()
        val nav = TvLinkEpisodeNavRegistry.nav
        val pb = LockscreenPlayback.from(view, nav, model.waiting)
        val bitmap = artwork(view.artworkBase64)
        val key = RenderKey(
            title = view.title, episode = view.episodeLabel, artHash = artKey,
            durationMs = view.durationMs, state = pb.state, canSeek = pb.canSeek,
            canPlayPause = pb.canPlayPause, showPrevious = pb.showPrevious, showNext = pb.showNext,
            waiting = model.waiting, starting = model.starting, finding = model.finding, tvName = view.tvName,
            hasSession = session != null,
        )
        val decision = gate.decide(key, pb.positionMs, pb.speed, android.os.SystemClock.elapsedRealtime())
        session?.let { s ->
            try {
                if (decision.rebuildNotification) {
                    s.setMetadata(
                        MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, view.title ?: "TV")
                            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle(model))
                            .putLong(MediaMetadata.METADATA_KEY_DURATION, view.durationMs.coerceAtLeast(-1L))
                            .apply { bitmap?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                            .build(),
                    )
                }
                if (decision.updatePlaybackState) s.setPlaybackState(playbackState(pb))
                applyVolume(s, view, model.waiting, busy)
            } catch (error: Throwable) {
                TvLinkLog.log("lockscreen render error=${error.javaClass.simpleName}")
            }
        }
        if (decision.rebuildNotification) {
            try {
                (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.notify(NOTIFICATION_ID, buildNotification(model, bitmap))
            } catch (_: Throwable) {
            }
        }
    }

    private fun subtitle(model: LockscreenModel): String {
        model.starting?.let { return if (model.finding) "Finding links for $it" else "Starting on $it" }
        if (model.waiting) return "Waiting for the TV"
        val view = model.view
        val where = "Playing on ${view.tvName}"
        return view.episodeLabel?.takeIf { it.isNotBlank() }?.let { "$it · $where" } ?: where
    }

    private fun playbackState(pb: LockscreenPlayback): PlaybackState {
        var actions = 0L
        if (pb.canPlayPause) actions = actions or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE
        if (pb.canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        if (pb.showPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (pb.showNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        val b = PlaybackState.Builder()
            .setState(pb.state, pb.positionMs, pb.speed, android.os.SystemClock.elapsedRealtime())
            .setActions(actions)
        if (pb.canSeek) {
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACTION_BACK, "-10s", android.R.drawable.ic_media_rew).build())
            b.addCustomAction(PlaybackState.CustomAction.Builder(ACTION_FWD, "+10s", android.R.drawable.ic_media_ff).build())
        }
        return b.build()
    }

    private fun applyVolume(s: MediaSession, view: PlayerRemoteView, waiting: Boolean, busy: Boolean) {
        val vol = view.volume
        if (vol == null || busy || view.reconnecting || waiting) {
            if (providerRange != -1) {
                s.setPlaybackToLocal(android.media.AudioAttributes.Builder().build())
                provider = null
                providerRange = -1
            }
            return
        }
        val range = LockscreenVolume.maxSteps(vol)
        if (range <= 0) return
        if (provider == null || providerRange != range) {
            val p = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, range, volumes.displayLevel(vol)) {
                override fun onSetVolumeTo(level: Int) = key { v -> volumes.setTo(v, level) }
                override fun onAdjustVolume(direction: Int) = key { v -> volumes.press(v, direction) }
            }
            provider = p
            providerRange = range
            s.setPlaybackToRemote(p)
        }
        provider?.currentVolume = volumes.displayLevel(vol)
    }

    /** A volume key press: re-check local playback first, then step from the pending target. */
    private fun key(next: (com.lagradost.cloudstream3.lanlink.wire.PlayerVolume) -> Int) {
        if (localBusy()) {
            lastModel?.let(::render)
            return
        }
        val v = TvLink.lockscreenModel().value.view.volume ?: return
        val level = next(v)
        provider?.currentVolume = volumes.displayLevel(v)
        TvLink.sendPhonePlayerVolume(level)
        scope.launch {
            delay(1_600L) // settle on the confirmed level
            val m = lastModel ?: return@launch
            val vol = m.view.volume ?: return@launch
            provider?.currentVolume = volumes.displayLevel(vol)
        }
    }

    private fun artwork(base64: String?): Bitmap? {
        if (base64.isNullOrEmpty()) { art = null; artKey = 0; return null }
        val key = base64.hashCode()
        if (key == artKey) return art
        artKey = key
        art = try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) { null }
        return art
    }

    private fun buildNotification(model: LockscreenModel, bitmap: Bitmap?): Notification {
        ensureChannel()
        val view = model.view
        val nav = TvLinkEpisodeNavRegistry.nav
        val pb = LockscreenPlayback.from(view, nav, model.waiting)
        if (session == null || localBusy()) {
            // Give the lock screen/media keys to the local player: no media style, no session.
            return NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_baseline_tv_24)
                .setContentTitle("TV Link")
                .setContentText("Connected to ${view.tvName.ifBlank { "TV" }}")
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(
                    packageManager.getLaunchIntentForPackage(packageName)?.let {
                        PendingIntent.getActivity(this, 0, it, PI_FLAGS)
                    },
                )
                .build()
        }
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_tv_24)
            .setContentTitle(view.title ?: "TV Link")
            .setContentText(subtitle(model))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setDeleteIntent(servicePi(ACTION_DISMISS))
            .setContentIntent(
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    PendingIntent.getActivity(this, 0, it, PI_FLAGS)
                },
            )
        bitmap?.let { b.setLargeIcon(it) }
        val actions = ArrayList<Int>()
        fun add(icon: Int, label: String, action: String) {
            b.addAction(icon, label, servicePi(action))
            actions.add(actions.size)
        }
        if (pb.showPrevious) add(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV)
        if (pb.canSeek) add(android.R.drawable.ic_media_rew, "-10s", ACTION_BACK)
        if (model.waiting) Unit
        else if (view.playing) add(android.R.drawable.ic_media_pause, "Pause", ACTION_PAUSE)
        else add(android.R.drawable.ic_media_play, "Play", ACTION_PLAY)
        if (pb.canSeek) add(android.R.drawable.ic_media_ff, "+10s", ACTION_FWD)
        if (pb.showNext) add(android.R.drawable.ic_media_next, "Next", ACTION_NEXT)
        val style = androidx.media.app.NotificationCompat.MediaStyle()
        val playIndex = (if (pb.showPrevious) 1 else 0) + (if (pb.canSeek) 1 else 0)
        style.setShowActionsInCompactView(*(listOf(playIndex) + listOfNotNull(
            if (pb.canSeek) playIndex - 1 else null,
            if (pb.canSeek) playIndex + 1 else null,
        )).filter { it in actions.indices }.take(3).toIntArray())
        try {
            session?.let { style.setMediaSession(android.support.v4.media.session.MediaSessionCompat.Token.fromToken(it.sessionToken)) }
        } catch (_: Throwable) {}
        b.setStyle(style)
        return b.build()
    }

    private fun servicePi(action: String): PendingIntent {
        val intent = Intent(this, TvLinkPhoneService::class.java).setAction(action)
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(this, action.hashCode(), intent, PI_FLAGS)
        } else {
            PendingIntent.getService(this, action.hashCode(), intent, PI_FLAGS)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "TV Link remote", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
    }

    private fun startAsForeground(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (error: Throwable) {
        TvLinkLog.log("lockscreen foreground refused error=${error.javaClass.simpleName}")
        false
    }

    private fun registerNetwork() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            override fun onAvailable(network: Network) {
                val previous = current
                current = network
                // A different default network makes the live socket stale: replace it at once.
                TvLink.onLockscreenNetworkChanged(replaceLive = previous != null && previous != network)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(cb)
            } else {
                cm.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), cb)
            }
            netCallback = cb
        } catch (_: Throwable) {
            try {
                cm.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), cb)
                netCallback = cb
            } catch (_: Throwable) {}
        }
    }

    private fun unregisterNetwork() {
        val cb = netCallback ?: return
        netCallback = null
        try { (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
    }

    companion object {
        const val ACTION_PLAY = "tvlink.lockscreen.PLAY"
        const val ACTION_PAUSE = "tvlink.lockscreen.PAUSE"
        const val ACTION_BACK = "tvlink.lockscreen.BACK10"
        const val ACTION_FWD = "tvlink.lockscreen.FWD10"
        const val ACTION_PREV = "tvlink.lockscreen.PREV"
        const val ACTION_NEXT = "tvlink.lockscreen.NEXT"
        const val ACTION_DISMISS = "tvlink.lockscreen.DISMISS"
        private const val CHANNEL_ID = "tvlink_remote"
        private const val NOTIFICATION_ID = 46911
        private const val MEDIA_BUTTON_REQUEST_CODE = 46912
        private const val SEEK_STEP_MS = 10_000L
        private val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
    }
}
