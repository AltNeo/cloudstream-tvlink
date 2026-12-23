package com.lagradost.cloudstream3.tvlink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Coordinates the foreground service with the app's current receiver authorization. */
internal object TvLinkReceiverBridge {
    private var appContext: Context? = null
    private var state: ObservedTvLinkState? = null
    private var noise: TvLinkReceiverNoise? = null
    private var authorization: ReceiverLiveAuthorization? = null
    private var runtime: TvLinkReceiverRuntime? = null
    private var serviceOwner: Any? = null
    private var runtimeOwner: Any? = null
    @Volatile private var bindingStore: com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore? = null
    private var desired = false
    private var pairingScreenVisible = false
    private val pairingWindow = PairingWindow()
    private val mutableConsentState = MutableStateFlow<ProfileBindingConsentUiState>(ProfileBindingConsentUiState.Idle)
    val consentState: StateFlow<ProfileBindingConsentUiState> = mutableConsentState

    @Volatile
    var sessionPort: ReceiverSessionPort? = null

    fun onConsentState(session: ReceiverSessionTransport, state: ProfileBindingConsentUiState) {
        mutableConsentState.value = state
    }

    @Volatile
    var lastError: IOException? = null
        private set
    var errorSink: ((IOException) -> Unit)? = null

    /** Called on the main thread once runtime state is ready, so a deferred start can proceed. */
    var onConfigured: (() -> Unit)? = null

    fun configure(
        context: Context,
        state: ObservedTvLinkState,
        noise: TvLinkReceiverNoise,
        authorization: ReceiverLiveAuthorization,
    ) {
        appContext = context.applicationContext
        this.state = state
        this.noise = noise
        this.authorization = authorization
        onConfigured?.invoke()
    }

    fun configureFailed(context: Context) {
        state = null
        noise = null
        authorization?.fence()
        requestStop(context)
    }

    fun requestStart(context: Context) {
        appContext = context.applicationContext
        desired = true
    }

    /** True once the service attached and created its runtime. */
    fun receiverAttached(): Boolean = runtime != null

    fun requestStop(context: Context?) {
        desired = false
        runtime?.stop()
        runtime = null
        runtimeOwner = null
        pairingWindow.close()
        val target = context?.applicationContext ?: appContext
        target?.stopService(Intent(target, TvLinkService::class.java))
    }

    fun invalidateOffer() {
        pairingWindow.close()
        runtime?.invalidateOffer()
    }

    fun fenceDispatchAuthorization() {
        authorization?.fence()
        runtime?.fenceDispatchAuthorization()
    }

    fun installBindingStore(store: com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore?) {
        bindingStore = store
    }

    /**
     * Fence the exact peer, durably remove its approval, then remove trust.
     * Approval failure preserves trust and reports failure; retries remain safe.
     */
    fun forgetPeer(peerId: String): Boolean {
        val current = state ?: return false
        val store = bindingStore ?: return false
        return forgetTvPeer(peerId,
            fence = { exactPeer ->
                (sessionPort as? TvLinkReceiverSessionPort)?.fencePeer(exactPeer)
                runtime?.onPeerForgotten(exactPeer)
            },
            forgetBinding = store::forgetPeerDurably,
            forgetTrust = current::forgetPeer,
        )
    }

    fun onPeerForgotten(peerId: String) {
        (sessionPort as? TvLinkReceiverSessionPort)?.onPeerForgotten(peerId)
        runtime?.onPeerForgotten(peerId)
        try { bindingStore?.forgetPeer(peerId) } catch (_: Throwable) {}
    }

    fun setPairingScreenVisible(visible: Boolean) {
        pairingScreenVisible = visible
        val current = runtime
        if (visible) {
            current?.setPairingScreenVisible(true)
        } else {
            current?.setPairingScreenVisible(false)
            pairingWindow.close()
        }
    }

    fun issuePairingOfferUri(): String? {
        val owner = runtimeOwner ?: return null
        if (serviceOwner !== owner) return null
        val current = runtime ?: return null
        if (!isCurrentRuntime(owner, current)) return null
        return current.issuePairingUri()
    }

    fun tryStartService(): ReceiverStartOutcome {
        val context = appContext ?: return ReceiverStartOutcome.NOT_READY
        if (!desired || state == null || noise == null || authorization?.current() == null) {
            return ReceiverStartOutcome.NOT_READY
        }
        val intent = Intent(context, TvLinkService::class.java)
        val component = if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        return if (component == null) ReceiverStartOutcome.NULL_SERVICE else ReceiverStartOutcome.STARTED
    }

    fun attachService(owner: Any) {
        serviceOwner = owner
        TvLinkLog.log("service-attach")
    }

    fun authorizedForService(owner: Any): Boolean =
        serviceOwner === owner && desired && state != null && noise != null &&
            authorization?.current() != null

    fun createRuntime(
        owner: Any,
        stopReceiver: () -> Unit,
        publishError: (IOException) -> Unit,
    ): TvLinkReceiverRuntime? {
        val currentState = state ?: return null
        val currentNoise = noise ?: return null
        val currentAuthorization = authorization ?: return null
        if (!authorizedForService(owner)) return null
        val created = TvLinkReceiverRuntime(
            state = currentState,
            noise = currentNoise,
            pairingWindow = pairingWindow,
            authorization = currentAuthorization,
            stopReceiver = stopReceiver,
            publishError = publishError,
            sessionPort = sessionPort,
        )
        created.setPairingScreenVisible(pairingScreenVisible)
        serviceOwner = owner
        runtimeOwner = owner
        runtime = created
        return created
    }

    fun isCurrentService(owner: Any): Boolean = serviceOwner === owner

    fun isCurrentRuntime(owner: Any, instance: TvLinkReceiverRuntime): Boolean =
        serviceOwner === owner && runtimeOwner === owner && runtime === instance

    fun onRuntimeStopped(owner: Any, instance: TvLinkReceiverRuntime?) {
        if (instance != null && runtime !== instance) return
        if (instance != null && runtime === instance) runtime = null
        if (runtimeOwner === owner) runtimeOwner = null
    }

    fun requestStopForService(owner: Any, context: Context) {
        if (serviceOwner !== owner) return
        requestStop(context)
    }

    fun detachService(owner: Any, instance: TvLinkReceiverRuntime?) {
        if (serviceOwner !== owner) return
        if (instance != null && runtime === instance) runtime = null
        if (runtimeOwner === owner) runtimeOwner = null
        serviceOwner = null
    }

    fun publishError(failure: IOException) {
        lastError = failure
        errorSink?.invoke(failure)
    }
}

/** Foreground receiver service; private and started only through the authorized foreground gate. */
class TvLinkService : Service() {
    private var runtime: TvLinkReceiverRuntime? = null
    private var failurePending = false
    private var failureSource: TvLinkReceiverRuntime? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        startInForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TvLinkReceiverBridge.attachService(this)
        if (!TvLinkReceiverBridge.authorizedForService(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val started = startReceiverServiceRuntime(
            create = ::createOwnedRuntime,
            start = { instance ->
                failurePending = false
                failureSource = null
                instance.start()
            },
            stopService = {
                TvLinkReceiverBridge.requestStopForService(this, this)
                stopSelf()
            },
            publishError = { failure ->
                TvLinkReceiverBridge.publishError(failure)
                stopSelf()
            },
        )
        if (started == null) return START_NOT_STICKY
        return START_NOT_STICKY
    }

    private fun createOwnedRuntime(): TvLinkReceiverRuntime? {
        runtime?.let { return it }
        val holder = arrayOfNulls<TvLinkReceiverRuntime>(1)
        val created = TvLinkReceiverBridge.createRuntime(
            owner = this,
            stopReceiver = { holder[0]?.let(::stopReceiver) },
            publishError = { failure -> holder[0]?.let { publishError(it, failure) } },
        ) ?: return null
        holder[0] = created
        runtime = created
        return created
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun stopReceiver(instance: TvLinkReceiverRuntime) = onMain {
        if (!TvLinkReceiverBridge.isCurrentService(this)) return@onMain
        if (runtime !== instance || !TvLinkReceiverBridge.isCurrentRuntime(this, instance)) {
            return@onMain
        }
        runtime = null
        instance.stop()
        TvLinkReceiverBridge.onRuntimeStopped(this, instance)
        failurePending = true
        failureSource = instance
        TvLinkReceiverBridge.requestStopForService(this, this)
        stopSelf()
    }

    private fun publishError(instance: TvLinkReceiverRuntime, failure: IOException) = onMain {
        if (!TvLinkReceiverBridge.isCurrentService(this) ||
            !failurePending ||
            failureSource !== instance
        ) {
            return@onMain
        }
        failurePending = false
        failureSource = null
        TvLinkReceiverBridge.publishError(failure)
        stopSelf()
    }

    override fun onDestroy() {
        TvLinkLog.log("service-destroy")
        val current = runtime
        runtime = null
        failurePending = false
        failureSource = null
        current?.stop()
        TvLinkReceiverBridge.onRuntimeStopped(this, current)
        TvLinkReceiverBridge.detachService(this, current)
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
