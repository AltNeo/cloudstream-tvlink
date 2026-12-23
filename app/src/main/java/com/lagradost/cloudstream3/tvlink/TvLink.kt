package com.lagradost.cloudstream3.tvlink

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.ui.account.AccountSelectActivity
import com.lagradost.cloudstream3.ui.account.AccountSelectActivity2
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal object TvLink {
    private val stateLock = Any()
    private val stateDeferred = CompletableDeferred<ObservedTvLinkState>()
    private val phoneActionsDeferred = CompletableDeferred<TvLinkPhoneActions>()
    private val phoneStateFlow = MutableStateFlow(TvLinkPhoneState())
    private var phoneRuntime: TvLinkPhoneRuntime? = null
    private var initialized = false
    private var runtimeRole: TvLinkUiRole? = null
    private var mounted = false
    @Volatile
    private var receiverState: ObservedTvLinkState? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val foregroundOwner = ForegroundOwner()
    private val activities = HashMap<ComponentActivity, LifecycleEventObserver>()
    private val discoveryHints = discoveryEndpointHints()
    private var receiverContext: Context? = null
    private val receiverAuthorization = receiverLiveAuthorization()
    private var accountLifecycleRegistered = false
    private val processMainAuthorization = ProcessMainAuthorization()
    private val startSupervisor = ReceiverStartSupervisor(
        hostReady = { receiverHostResumed() },
        isAttached = { TvLinkReceiverBridge.receiverAttached() },
        tryStart = { TvLinkReceiverBridge.tryStartService() },
        timer = StartTimer { delayMillis, action -> scheduleStart(delayMillis, action) },
    )
    private val accountResume = ReceiverAccountResume(
        accountAuthorized = { runtimeRole == TvLinkUiRole.TV && accountAuthorized() },
        hasStartedEligible = { startedEligibleActivities().isNotEmpty() },
        resume = { resumeAfterAccountSelection() },
    )
    private val receiverGate = receiverForeground(
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        startReceiver = { startReceiverService() },
        invalidatePairingOffer = { TvLinkReceiverBridge.invalidateOffer() },
        stopReceiver = { stopReceiverService() },
    )

    /** Untrusted discovery candidates for the authenticated reconnect owner. */
    val discoveryEndpoints: StateFlow<List<ManualEndpoint>> = discoveryHints.endpoints

    /** Observable immutable phone connection state for the task 3 UI. */
    val phoneState: StateFlow<TvLinkPhoneState> = phoneStateFlow

    /** Phone state/actions, ready once an eligible phone activity has attached. */
    suspend fun awaitPhoneActions(): TvLinkPhoneActions = phoneActionsDeferred.await()

    /** Attaches an eligible app activity once on the main thread. */
    fun attach(activity: ComponentActivity) {
        if (!isEligible(activity)) return
        if (activities.containsKey(activity)) return
        val role = if (isLayout(TV)) TvLinkUiRole.TV else TvLinkUiRole.PHONE
        val appContext = activity.applicationContext ?: activity
        receiverContext = appContext
        registerAccountLifecycle(activity.application)
        val shouldStart = synchronized(stateLock) {
            if (runtimeRole == null) runtimeRole = role
            if (initialized) false else {
                initialized = true
                true
            }
        }
        trackActivity(activity)
        if (shouldStart) initializeState(appContext)
    }

    /** Returns the shared state initialized by an eligible activity, without initializing it. */
    suspend fun awaitState(): ObservedTvLinkState = stateDeferred.await()

    /** Minimal main-thread launch-host view over the existing activity lifecycle/auth snapshot. */
    internal fun currentLaunchHost(): TvLinkHostAuthSnapshot? {
        if (runtimeRole != TvLinkUiRole.TV) return null
        val activity = activities.keys.firstOrNull {
            val host = receiverHost(it)
            (host == ReceiverHost.MAIN || host == ReceiverHost.SETTINGS) &&
                it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        } ?: return null
        return TvLinkHostAuthSnapshot(
            host = receiverHost(activity),
            activity = activity,
            authorization = receiverAuthorization.current(),
        )
    }

    internal fun isPinnedPlayCaller(peerId: String): Boolean {
        if (peerId.isBlank()) return false
        return try {
            receiverState?.peer(peerId)?.grants?.contains("play") == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isEligible(activity: ComponentActivity): Boolean =
        activity is MainActivity || activity is TvLinkSettingsActivity

    private fun initializeState(appContext: Context) {
        ioScope.launch {
            val opened = try {
                openTvLinkRuntime(appContext)
            } catch (error: Throwable) {
                stateDeferred.completeExceptionally(error)
                phoneActionsDeferred.completeExceptionally(error)
                mainHandler.post { TvLinkReceiverBridge.configureFailed(appContext) }
                return@launch
            }
            val state = try {
                observeTvLinkState(opened.state)
            } catch (error: Throwable) {
                stateDeferred.completeExceptionally(error)
                phoneActionsDeferred.completeExceptionally(error)
                mainHandler.post { TvLinkReceiverBridge.configureFailed(appContext) }
                return@launch
            }
            receiverState = state
            stateDeferred.complete(state)
            mainHandler.post { mountRuntime(appContext, state, opened.noise) }
        }
    }

    private fun mountRuntime(
        appContext: Context,
        state: ObservedTvLinkState,
        noise: TvLinkReceiverNoise,
    ) {
        if (mounted) return
        mounted = true
        if (runtimeRole == TvLinkUiRole.TV) {
            TvLinkReceiverBridge.onConfigured = { startSupervisor.ensure() }
            TvLinkReceiverBridge.configure(appContext, state, noise, receiverAuthorization)
            mainScope.launch {
                DataStoreHelper.selectedAccountNumberFlow.drop(1).collect {
                    fenceReceiverAuthorization()
                    accountResume.accountSelected()
                }
            }
            return
        }
        if (runtimeRole != TvLinkUiRole.PHONE) return
        val phone = productionTvLinkPhoneRuntime(
            state = state,
            noise = noise,
            discoveryHints = discoveryHints,
            phoneStateSink = phoneStateFlow,
        )
        phoneRuntime = phone
        TvLinkPhoneBridge.install(phone)
        phoneActionsDeferred.complete(phone)
        fun updateActive(pairedCount: Int) {
            val started = foregroundOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            discoveryHints.setActive(started && pairedCount > 0)
            phone.setPairedPeerCount(pairedCount)
            phone.setForeground(started)
        }
        foregroundOwner.lifecycle.addObserver(LifecycleEventObserver { _, _ ->
            updateActive(state.pairedPeerCount.value)
        })
        mainScope.launch {
            state.pairedPeerCount.collect { count -> updateActive(count) }
        }
        mountAppDiscovery(
            role = TvLinkUiRole.PHONE,
            lifecycle = foregroundOwner.lifecycle,
            scope = mainScope,
            pairedPeerCount = state.pairedPeerCount,
            apiLevel = Build.VERSION.SDK_INT,
            operations = frameworkNsdOperations(appContext),
            onResolved = discoveryHints::resolved,
        )
    }

    private fun trackActivity(activity: ComponentActivity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> onActivityStarted(activity)
                Lifecycle.Event.ON_RESUME ->
                    if (receiverHost(activity) != ReceiverHost.OTHER) startSupervisor.ensure()
                Lifecycle.Event.ON_STOP -> {
                    foregroundOwner.stopped(activity)
                    receiverGate.stopped(activity)
                }
                Lifecycle.Event.ON_DESTROY -> {
                    foregroundOwner.remove(activity)
                    receiverGate.stopped(activity)
                    activities.remove(activity)
                }
                else -> Unit
            }
        }
        activities[activity] = observer
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onActivityStarted(activity)
        }
        activity.lifecycle.addObserver(observer)
    }

    private fun onActivityStarted(activity: ComponentActivity) {
        val host = receiverHost(activity)
        if (host == ReceiverHost.MAIN) {
            if (accountAuthorized()) {
                receiverAuthorization.authorizeMain()
                processMainAuthorization.granted()
            } else {
                receiverAuthorization.fence()
                processMainAuthorization.cleared()
                startSupervisor.cancel("unauthorized-main")
            }
        } else if (host == ReceiverHost.SETTINGS && runtimeRole == TvLinkUiRole.TV &&
            processMainAuthorization.shouldReauthorizeSettings(
                accountAuthorized(),
                receiverAuthorization.current(),
            )
        ) {
            // Same process returning from a plain background stop: issue a new token.
            receiverAuthorization.authorizeMain()
        }
        foregroundOwner.started(activity)
        if (host != ReceiverHost.OTHER) accountResume.eligibleStarted()
        receiverGate.started(activity, host, receiverAuthorized(host))
        // The gate latches after one request; make sure a service actually attaches.
        if (host != ReceiverHost.OTHER) startSupervisor.ensure()
    }

    private fun receiverHost(activity: ComponentActivity): ReceiverHost = when (activity) {
        is MainActivity -> ReceiverHost.MAIN
        is TvLinkSettingsActivity -> ReceiverHost.SETTINGS
        else -> ReceiverHost.OTHER
    }

    private fun receiverAuthorized(host: ReceiverHost): Boolean {
        if (runtimeRole != TvLinkUiRole.TV || host == ReceiverHost.OTHER) return false
        if (!accountAuthorized()) return false
        return receiverAuthorization.current() != null
    }

    private fun accountAuthorized(): Boolean = try {
        val account = DataStoreHelper.getCurrentAccount()
        account != null && account.lockPin == null
    } catch (_: Throwable) {
        false
    }

    private fun startedEligibleActivities(): List<ComponentActivity> =
        activities.keys.filter {
            receiverHost(it) != ReceiverHost.OTHER &&
                it.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }

    /** Account selection handed off in this process: authorize and start for started hosts. */
    private fun resumeAfterAccountSelection() {
        if (receiverAuthorization.current() == null) receiverAuthorization.authorizeMain()
        processMainAuthorization.granted()
        startedEligibleActivities().forEach { activity ->
            val host = receiverHost(activity)
            receiverGate.started(activity, host, receiverAuthorized(host))
        }
    }

    private fun selectionFromMainOrEditing(activity: Activity): Boolean {
        val intent = activity.intent
        return when (activity) {
            is AccountSelectActivity2 ->
                intent.getBooleanExtra(AccountSelectActivity2.IS_FROM_MAIN_ACTIVITY, false) ||
                    intent.getBooleanExtra(AccountSelectActivity2.IS_EDITING_FROM_MAIN_ACTIVITY, false)
            is AccountSelectActivity ->
                intent.getBooleanExtra("isFromMainActivity", false) ||
                    intent.getBooleanExtra("isEditingFromMainActivity", false)
            else -> true
        }
    }

    private fun selectionLoggedIn(activity: Activity): Boolean = when (activity) {
        is AccountSelectActivity -> AccountSelectActivity.hasLoggedIn
        is AccountSelectActivity2 -> AccountSelectActivity2.hasLoggedIn
        else -> false
    }

    private fun fenceReceiverAuthorization() {
        startSupervisor.cancel("fence")
        processMainAuthorization.cleared()
        receiverAuthorization.fence()
        TvLinkReceiverBridge.fenceDispatchAuthorization()
        receiverGate.fenceAuthorization()
    }

    private fun registerAccountLifecycle(application: Application) {
        if (accountLifecycleRegistered) return
        accountLifecycleRegistered = true
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is AccountSelectActivity || activity is AccountSelectActivity2) {
                    fenceReceiverAuthorization()
                    accountResume.selectionCreated(
                        activity = activity,
                        fromMainOrEditing = selectionFromMainOrEditing(activity),
                        loggedInAtCreate = selectionLoggedIn(activity),
                    )
                }
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity is AccountSelectActivity || activity is AccountSelectActivity2) {
                    fenceReceiverAuthorization()
                    accountResume.selectionStarted(activity)
                }
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activity is AccountSelectActivity || activity is AccountSelectActivity2) {
                    accountResume.selectionDestroyed(
                        activity = activity,
                        finishing = activity.isFinishing,
                        loggedInAfter = selectionLoggedIn(activity),
                    )
                }
            }
        })
    }

    private fun startReceiverService() {
        if (runtimeRole != TvLinkUiRole.TV) return
        val context = receiverContext ?: return
        TvLinkReceiverBridge.requestStart(context)
        startSupervisor.request()
    }

    private fun scheduleStart(delayMillis: Long, action: () -> Unit): () -> Unit {
        val task = Runnable { action() }
        mainHandler.postDelayed(task, delayMillis)
        return { mainHandler.removeCallbacks(task) }
    }

    /** Foreground service starts are only reliable once a host is RESUMED, not merely STARTED. */
    private fun receiverHostResumed(): Boolean =
        runtimeRole == TvLinkUiRole.TV &&
            receiverAuthorization.current() != null &&
            accountAuthorized() &&
            activities.keys.any {
                receiverHost(it) != ReceiverHost.OTHER &&
                    it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }

    private fun stopReceiverService() {
        startSupervisor.cancel("stop")
        accountResume.receiverStopped()
        receiverAuthorization.fence()
        TvLinkReceiverBridge.requestStop(receiverContext)
    }

    private class ForegroundOwner : LifecycleOwner {
        override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this).apply {
            currentState = Lifecycle.State.CREATED
        }
        private val started = HashSet<ComponentActivity>()

        fun started(activity: ComponentActivity) {
            started += activity
            update()
        }

        fun stopped(activity: ComponentActivity) {
            started -= activity
            update()
        }

        fun remove(activity: ComponentActivity) {
            started -= activity
            update()
        }

        private fun update() {
            val target = if (started.isEmpty()) Lifecycle.State.CREATED else Lifecycle.State.STARTED
            if (lifecycle.currentState != target) lifecycle.currentState = target
        }
    }
}
