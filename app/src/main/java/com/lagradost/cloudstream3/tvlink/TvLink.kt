package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal object TvLink {
    private val stateLock = Any()
    private val stateDeferred = CompletableDeferred<ObservedTvLinkState>()
    private var initialized = false
    private var runtimeRole: TvLinkUiRole? = null
    private var mounted = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val foregroundOwner = ForegroundOwner()
    private val activities = HashMap<ComponentActivity, LifecycleEventObserver>()
    private val discoveryHints = discoveryEndpointHints()

    /** Untrusted discovery candidates for the authenticated reconnect owner. */
    val discoveryEndpoints: StateFlow<List<ManualEndpoint>> = discoveryHints.endpoints

    /** Attaches an eligible app activity once on the main thread. */
    fun attach(activity: ComponentActivity) {
        if (!isEligible(activity)) return
        if (activities.containsKey(activity)) return
        val role = if (isLayout(TV)) TvLinkUiRole.TV else TvLinkUiRole.PHONE
        trackActivity(activity)
        val appContext = activity.applicationContext ?: activity
        val shouldStart = synchronized(stateLock) {
            if (runtimeRole == null) runtimeRole = role
            if (initialized) false else {
                initialized = true
                true
            }
        }
        if (shouldStart) initializeState(appContext)
    }

    /** Returns the shared state initialized by an eligible activity, without initializing it. */
    suspend fun awaitState(): ObservedTvLinkState = stateDeferred.await()

    private fun isEligible(activity: ComponentActivity): Boolean =
        activity is MainActivity || activity is TvLinkSettingsActivity

    private fun initializeState(appContext: Context) {
        ioScope.launch {
            val state = try {
                observeTvLinkState(openTvLinkState(appContext))
            } catch (error: Throwable) {
                stateDeferred.completeExceptionally(error)
                return@launch
            }
            stateDeferred.complete(state)
            mainHandler.post { mountRuntime(appContext, state) }
        }
    }

    private fun mountRuntime(appContext: Context, state: ObservedTvLinkState) {
        if (mounted) return
        mounted = true
        if (runtimeRole != TvLinkUiRole.PHONE) return
        fun updateActive(pairedCount: Int) {
            discoveryHints.setActive(
                foregroundOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    pairedCount > 0,
            )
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
                Lifecycle.Event.ON_START -> foregroundOwner.started(activity)
                Lifecycle.Event.ON_STOP -> foregroundOwner.stopped(activity)
                Lifecycle.Event.ON_DESTROY -> {
                    foregroundOwner.remove(activity)
                    activities.remove(activity)
                }
                else -> Unit
            }
        }
        activities[activity] = observer
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            foregroundOwner.started(activity)
        }
        activity.lifecycle.addObserver(observer)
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
