package com.lagradost.cloudstream3.tvlink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import java.io.IOException

/** Coordinates the foreground service with the app's current receiver authorization. */
internal object TvLinkReceiverBridge {
    private var appContext: Context? = null
    private var state: ObservedTvLinkState? = null
    private var noise: TvLinkReceiverNoise? = null
    private var runtime: TvLinkReceiverRuntime? = null
    private var desired = false
    private val pairingWindow = PairingWindow()

    @Volatile
    var lastError: IOException? = null
        private set
    var errorSink: ((IOException) -> Unit)? = null

    fun configure(context: Context, state: ObservedTvLinkState, noise: TvLinkReceiverNoise) {
        appContext = context.applicationContext
        this.state = state
        this.noise = noise
        if (desired) startServiceIfReady()
    }

    fun configureFailed(context: Context) {
        state = null
        noise = null
        requestStop(context)
    }

    fun requestStart(context: Context) {
        appContext = context.applicationContext
        desired = true
        startServiceIfReady()
    }

    fun requestStop(context: Context?) {
        desired = false
        runtime?.stop()
        runtime = null
        pairingWindow.close()
        val target = context?.applicationContext ?: appContext
        target?.stopService(Intent(target, TvLinkService::class.java))
    }

    fun invalidateOffer() {
        pairingWindow.close()
        runtime?.invalidateOffer()
    }

    private fun startServiceIfReady() {
        val context = appContext ?: return
        if (!desired || state == null || noise == null) return
        ContextCompat.startForegroundService(context, Intent(context, TvLinkService::class.java))
    }

    fun authorizedForService(): Boolean = desired && state != null && noise != null

    fun createRuntime(
        stopReceiver: () -> Unit,
        publishError: (IOException) -> Unit,
    ): TvLinkReceiverRuntime? {
        val currentState = state ?: return null
        val currentNoise = noise ?: return null
        if (!authorizedForService()) return null
        val created = TvLinkReceiverRuntime(
            state = currentState,
            noise = currentNoise,
            pairingWindow = pairingWindow,
            stopReceiver = stopReceiver,
            publishError = publishError,
        )
        runtime = created
        return created
    }

    fun onRuntimeStopped(instance: TvLinkReceiverRuntime) {
        if (runtime === instance) runtime = null
    }

    fun publishError(failure: IOException) {
        lastError = failure
        errorSink?.invoke(failure)
    }
}

/** Foreground receiver service; private and started only through the authorized foreground gate. */
class TvLinkService : Service() {
    private var runtime: TvLinkReceiverRuntime? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!TvLinkReceiverBridge.authorizedForService()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (runtime == null) {
            runtime = TvLinkReceiverBridge.createRuntime(
                stopReceiver = ::stopReceiver,
                publishError = ::publishError,
            )
        }
        runtime?.start()
        return START_NOT_STICKY
    }

    private fun stopReceiver() {
        val current = runtime
        runtime = null
        current?.stop()
        if (current != null) TvLinkReceiverBridge.onRuntimeStopped(current)
        TvLinkReceiverBridge.requestStop(this)
        stopSelf()
    }

    private fun publishError(failure: IOException) {
        TvLinkReceiverBridge.publishError(failure)
        stopSelf()
    }

    override fun onDestroy() {
        val current = runtime
        runtime = null
        current?.stop()
        if (current != null) TvLinkReceiverBridge.onRuntimeStopped(current)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "TV Link receiver",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_tv_24)
            .setContentTitle("TV Link")
            .setContentText("Ready for paired devices on your local network")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val CHANNEL_ID = "tvlink_receiver"
        const val NOTIFICATION_ID = 46910
    }
}
