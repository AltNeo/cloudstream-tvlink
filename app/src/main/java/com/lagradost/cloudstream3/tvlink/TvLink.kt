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
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.ui.account.AccountSelectActivity
import com.lagradost.cloudstream3.ui.account.AccountSelectActivity2
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkHandoffBackend
import com.lagradost.cloudstream3.tvlink.handoff.UpstreamHeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvPort
import com.lagradost.cloudstream3.tvlink.player.TvLinkMediaBarHost
import com.lagradost.cloudstream3.tvlink.player.TvLinkPlayerBridge
import com.lagradost.cloudstream3.tvlink.player.TvLinkPlayerController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

internal object TvLink {
    private val stateLock = Any()
    private val stateDeferred = CompletableDeferred<ObservedTvLinkState>()
    private val phoneActionsDeferred = CompletableDeferred<TvLinkPhoneActions>()
    private val phoneStateFlow = MutableStateFlow(TvLinkPhoneState())
    private val phonePlayerStateFlow = MutableStateFlow(PlayerRemoteView())
    private val handoffBackendDeferred = CompletableDeferred<TvLinkPhoneHandoff>()
    private var phoneRuntime: TvLinkPhoneRuntime? = null
    private var phonePlayerController: TvLinkPlayerController? = null
    internal var phoneRemote: com.lagradost.cloudstream3.tvlink.remote.PhoneRemoteController? = null
        private set
    private var phoneBindingStore: ProfileBindingStore? = null
    private var tvBindingStore: ProfileBindingStore? = null
    @Volatile
    private var phoneHandoffBackend: TvLinkPhoneHandoff? = null
    @Volatile
    private var phoneHostEligible = false
    private var initialized = false
    private var runtimeRole: TvLinkUiRole? = null
    private var mounted = false
    @Volatile
    private var receiverState: ObservedTvLinkState? = null
    private val receiverOwnedPromptFlow = MutableStateFlow<TvLinkOwnedPrompt?>(null)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val foregroundOwner = ForegroundOwner()
    private val activities = HashMap<ComponentActivity, LifecycleEventObserver>()
    private val discoveryHints = discoveryEndpointHints()
    private var receiverContext: Context? = null
    private val receiverAuthorization = receiverLiveAuthorization()
    private var receiverSessionPort: ReceiverSessionPort? = null
    @Volatile
    private var consentHostEligible = false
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

    /** Shared media-bar state for the phone (survives rotation). */
    internal val phonePlayerState: StateFlow<PlayerRemoteView> = phonePlayerStateFlow

    internal fun sendPhonePlayerAction(action: PlayerAction, arg: Long? = null) {
        phonePlayerController?.send(action, arg)
    }

    internal fun sendPhonePlayerOption(group: PlayerOptionGroup, optionId: Long) {
        phonePlayerController?.selectOption(group, optionId)
    }

    internal fun sendPhonePlayerVolume(level: Int) {
        phonePlayerController?.setVolume(level)
    }

    internal fun sendPhonePlayerEpisode(action: PlayerEpisodeAction) {
        phonePlayerController?.sendEpisode(action)
    }

    /* ---- lock screen player (1C) ---- */
    private var lockscreen: com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenController? = null

    internal fun lockscreenFinding(tvName: String) { mainScope.launch { lockscreen?.onFinding(tvName) } }
    internal fun lockscreenFindingEnded() { mainScope.launch { lockscreen?.onSendEnded() } }
    private val remoteHost: com.lagradost.cloudstream3.tvlink.remote.TvRemoteHost? by lazy {
        receiverContext?.let { ctx ->
            com.lagradost.cloudstream3.tvlink.remote.TvRemoteHost(ctx.applicationContext, ::resumedActivity)
        }
    }

    /** The CloudStream activity currently in front on the TV (null when the app is not in front). */
    internal fun resumedActivity(): android.app.Activity? =
        activities.keys.firstOrNull { it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }

    /** An account was deleted: its synced-progress state, backups and any phone/TV binding go with it. */
    internal fun onAccountDeleted(keyIndex: Int) {
        try {
            com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onAccountDeleted(keyIndex)
            phoneBindingStore?.revokeBindingsForAccount(com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSide.PHONE, keyIndex)
            tvBindingStore?.revokeBindingsForAccount(com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSide.TV, keyIndex)
        } catch (_: Throwable) {
        }
    }

    internal fun onLockscreenDismissed() { lockscreen?.onDismissed() }
    internal fun onLockscreenServiceStopped() { lockscreen?.onServiceStopped() }
    internal fun onLockscreenNetworkChanged(replaceLive: Boolean) { phoneRuntime?.onNetworkChanged(replaceLive) }
    private val emptyLockscreenModel = MutableStateFlow(com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenModel())
    internal fun lockscreenModel(): StateFlow<com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenModel> =
        lockscreen?.model ?: emptyLockscreenModel
    internal fun castActive(): Boolean = activities.keys.any {
        (it as? MainActivity)?.mSessionManager?.currentCastSession?.isConnected == true
    }

    private fun mountLockscreen(appContext: Context, phone: TvLinkPhoneRuntime) {
        lockscreen = com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenController(
            scope = mainScope,
            view = phonePlayerStateFlow,
            phone = phoneStateFlow,
            nowMs = { System.nanoTime() / 1_000_000L },
            setHold = { phone.setBackgroundHold(it) },
            startService = { com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenPlatform.startService(appContext) },
            stopService = { com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenPlatform.stopService(appContext) },
            askNotificationPermission = { askNotificationPermissionOnce(appContext) },
        ).also { it.start() }
    }

    private fun askNotificationPermissionOnce(appContext: Context): Boolean {
        val prefs = appContext.getSharedPreferences("tvlink_lockscreen", Context.MODE_PRIVATE)
        val granted = Build.VERSION.SDK_INT < 33 ||
            appContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return com.lagradost.cloudstream3.tvlink.lockscreen.askNotificationOnce(
            sdk = Build.VERSION.SDK_INT,
            granted = granted,
            alreadyAsked = prefs.getBoolean("asked", false),
            request = {
                val host = activities.keys.firstOrNull { it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
                if (host == null) false else try {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        host, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 46912,
                    )
                    true
                } catch (_: Throwable) {
                    false
                }
            },
            markAsked = { prefs.edit().putBoolean("asked", true).apply() },
        )
    }

    internal fun isTvRole(): Boolean = runtimeRole == TvLinkUiRole.TV

    /** Phone state/actions, ready once an eligible phone activity has attached. */
    suspend fun awaitPhoneActions(): TvLinkPhoneActions = phoneActionsDeferred.await()

    /** Typed live-session gateway for the phone handoff coordinator/backend worker. */
    suspend fun awaitPhoneGateway(): TvLinkPhoneLiveGateway =
        phoneActionsDeferred.await() as TvLinkPhoneLiveGateway

    internal fun currentPhoneGateway(): TvLinkPhoneLiveGateway? =
        phoneRuntime as? TvLinkPhoneLiveGateway

    suspend fun awaitHandoffBackend(): TvLinkHandoffBackend = handoffBackendDeferred.await()

    suspend fun awaitPhoneHandoff(): TvLinkPhoneHandoff = handoffBackendDeferred.await()

    internal fun currentHandoffBackend(): TvLinkHandoffBackend? = phoneHandoffBackend

    internal fun currentPhoneHandoff(): TvLinkPhoneHandoff? = phoneHandoffBackend

    /** Real TV consent host port for the future UI host (Sonnet 7ff). */
    internal fun receiverConsentPort(): TvLinkReceiverSessionPort? =
        receiverSessionPort as? TvLinkReceiverSessionPort

    internal fun continueWatchingPort(): ContinueWatchingTvPort? =
        receiverSessionPort as? ContinueWatchingTvPort

    internal val receiverOwnedPrompt: StateFlow<TvLinkOwnedPrompt?> = receiverOwnedPromptFlow

    internal val receiverConsentPrompt: StateFlow<TvLinkOwnedPrompt?>?
        get() = receiverConsentPort()?.prompt

    internal fun queueReceiverConsentFailure(operation: String, error: Throwable): Boolean =
        receiverConsentPort()?.queueFailure(operation, error) ?: false

    /** Exact-owned-session phone failure cleanup for host adapters: log + terminal clear. */
    internal fun notifyPhoneConsentFailure(operation: String, error: Throwable): Boolean {
        TvLinkFailureLog.log(operation, error)
        val backend = phoneHandoffBackend ?: return false
        val runtime = phoneRuntime ?: return false
        return try {
            ioScope.launch {
                try {
                    backend.onSessionDisconnected()
                    backend.updateTargets(emptyList())
                    runtime.disconnect()
                } catch (cleanupError: Throwable) {
                    TvLinkFailureLog.log("$operation-clear", cleanupError)
                }
            }
            true
        } catch (executorError: Throwable) {
            TvLinkFailureLog.log("$operation-executor", executorError)
            false
        }
    }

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
        TvLinkHandoffHost.attach(activity, role)
        if (role == TvLinkUiRole.TV) {
            (activity as? MainActivity)?.let { TvLinkPlayerBridge.attachHost(it) }
        }
        if (role == TvLinkUiRole.PHONE) {
            (activity as? MainActivity)?.let {
                TvLinkMediaBarHost.attach(it)
                com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.attachPhoneHost(it)
            }
        }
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

    /** TV consent UI may show only on an authorized, RESUMED Main or TV Link Settings host. */
    internal fun consentUiEligible(activity: ComponentActivity): Boolean =
        runtimeRole == TvLinkUiRole.TV &&
            receiverHost(activity) != ReceiverHost.OTHER &&
            receiverAuthorization.current() != null &&
            accountAuthorized() &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    internal fun tvConsentActions(): TvLinkReceiverSessionPort? = receiverSessionPort as? TvLinkReceiverSessionPort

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
                handoffBackendDeferred.completeExceptionally(error)
                mainHandler.post { TvLinkReceiverBridge.configureFailed(appContext) }
                return@launch
            }
            val state = try {
                observeTvLinkState(opened.state)
            } catch (error: Throwable) {
                stateDeferred.completeExceptionally(error)
                phoneActionsDeferred.completeExceptionally(error)
                handoffBackendDeferred.completeExceptionally(error)
                mainHandler.post { TvLinkReceiverBridge.configureFailed(appContext) }
                return@launch
            }
            receiverState = state
            if (runtimeRole == TvLinkUiRole.PHONE) {
                phoneBindingStore = try {
                    ProfileBindingStore(File(appContext.noBackupFilesDir, "tvlink")).also {
                        it.onChanged = { com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onAuthorizationChanged() }
                    }
                } catch (_: Throwable) {
                    null
                }
            }
            if (runtimeRole == TvLinkUiRole.TV) {
                receiverSessionPort = try {
                    val bindingStore = ProfileBindingStore(File(appContext.noBackupFilesDir, "tvlink"))
                    tvBindingStore = bindingStore
                    bindingStore.onChanged = { com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onAuthorizationChanged() }
                    TvLinkReceiverBridge.installBindingStore(bindingStore)
                    val launcher = createProductionTvLauncher(
                        bindingStore = bindingStore,
                        hostPort = TvLinkLaunchHost(),
                    )
                    createProductionReceiverSessionPort(
                        bindingStore = bindingStore,
                        launcher = launcher,
                        contextProvider = { session -> tvConsentContext(state, session) },
                        onConsentState = { session, uiState ->
                            TvLinkReceiverBridge.onConsentState(session, uiState)
                        },
                        hostKindProvider = {
                            when (currentLaunchHost()?.host) {
                                ReceiverHost.SETTINGS -> com.lagradost.cloudstream3.tvlink.handoff.TvHostKind.SETTINGS
                                ReceiverHost.MAIN -> com.lagradost.cloudstream3.tvlink.handoff.TvHostKind.MAIN
                                else -> null
                            }
                        },
                        onPlayerSessionOpened = { session ->
                            TvLinkPlayerBridge.onSessionOpened(session)
                            remoteHost?.onSessionOpened(session)
                        },
                        onPlayerSessionClosed = { session ->
                            TvLinkPlayerBridge.onSessionClosed(session)
                            remoteHost?.onSessionClosed(session)
                        },
                        onPlayerCommand = { session, command ->
                            TvLinkPlayerBridge.onCommand(session, command)
                        },
                        onPlayerOptionCommand = { session, command ->
                            TvLinkPlayerBridge.onOptionCommand(session, command)
                        },
                        onPlayerVolumeCommand = { session, command ->
                            TvLinkPlayerBridge.onVolumeCommand(session, command)
                        },
                        onPlayerEpisodeCommand = { session, command ->
                            TvLinkPlayerBridge.onEpisodeCommand(session, command)
                        },
                        onRemotePayload = { session, payload -> remoteHost?.onPayload(session, payload) },
                        continueWatchingHook = TvLinkContinueWatching,
                        phoneNameProvider = { peerId -> receiverState?.peer(peerId)?.name },
                    ).also { port ->
                        TvLinkPlayerBridge.attachEpisodePort(port)
                        val progressManager = com.lagradost.cloudstream3.tvlink.progress.createProductionProgressManager(
                            isTv = true,
                            transport = object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTransport {
                                override fun sendClock(peerId: String, token: String, generation: Long, clock: com.lagradost.cloudstream3.lanlink.wire.ProgressClock): Boolean =
                                    port.sendProgressPayload(peerId, token, generation, clock)
                                override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage): Boolean =
                                    port.sendProgressPayload(peerId, token, generation, page)
                                override fun sendRequestPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage): Boolean =
                                    port.sendProgressPayload(peerId, token, generation, page)
                                override fun sendEntryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage): Boolean =
                                    port.sendProgressPayload(peerId, token, generation, page)
                            },
                            authorizePeer = { peerId, profile ->
                                progressProfileAuthorized(bindingStore, peerId, profile, isTv = true)
                            },
                        )
                        port.setProgressSyncHook(progressManager)
                        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.install(progressManager, isTv = true)
                        ioScope.launch {
                            port.prompt.collect { receiverOwnedPromptFlow.value = it }
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
            }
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
            TvLinkReceiverBridge.sessionPort = receiverSessionPort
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
        val bindingStore = phoneBindingStore
        var phoneRuntimeRef: TvLinkPhoneRuntime? = null
        val progressManager = com.lagradost.cloudstream3.tvlink.progress.createProductionProgressManager(
            isTv = false,
            transport = object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTransport {
                override fun sendClock(peerId: String, token: String, generation: Long, clock: com.lagradost.cloudstream3.lanlink.wire.ProgressClock): Boolean =
                    phoneRuntimeRef?.sendProgressPayloadBlocking(peerId, token, generation, clock) ?: false
                override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage): Boolean =
                    phoneRuntimeRef?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
                override fun sendRequestPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage): Boolean =
                    phoneRuntimeRef?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
                override fun sendEntryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage): Boolean =
                    phoneRuntimeRef?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
            },
            authorizePeer = { peerId, profile ->
                progressProfileAuthorized(bindingStore, peerId, profile, isTv = false)
            },
        )
        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.install(progressManager, isTv = false)
        val phone = productionTvLinkPhoneRuntime(
            state = state,
            noise = noise,
            discoveryHints = discoveryHints,
            phoneStateSink = phoneStateFlow,
            localDeviceName = { TvLinkDeviceName.phone(appContext) },
            progressSyncHook = progressManager,
        )
        phoneRuntimeRef = phone
        phoneRuntime = phone
        TvLinkPhoneBridge.install(phone, bindingStore)
        phoneActionsDeferred.complete(phone)
        val playerController = TvLinkPlayerController(
            scope = mainScope,
            stateSink = phonePlayerStateFlow,
            sendCommand = { outgoing ->
                phoneRuntime?.sendPlayerCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                ) ?: false
            },
            sendOptionCommand = { outgoing ->
                phoneRuntime?.sendPlayerOptionCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                ) ?: false
            },
            sendVolumeCommand = { outgoing ->
                phoneRuntime?.sendPlayerVolumeCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                ) ?: false
            },
            sendEpisodeCommand = { outgoing ->
                phoneRuntime?.sendPlayerEpisodeCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                ) ?: false
            },
            log = { TvLinkLog.log(it) },
        )
        playerController.start()
        phonePlayerController = playerController
        com.lagradost.cloudstream3.tvlink.remote.PhoneRemoteController(
            scope = mainScope,
            targets = phone.targets,
            send = { payload, t -> phone.sendRemote(payload, t.peerId, t.sessionToken, t.sessionGeneration) },
        ).also { remote ->
            phone.remoteInboundListener = { target, payload -> remote.onInbound(target, payload) }
            remote.start()
            phoneRemote = remote
        }
        com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNavRegistry.nav = playerController
        mountLockscreen(appContext, phone)
        if (bindingStore == null) {
            handoffBackendDeferred.completeExceptionally(
                IllegalStateException("TV Link handoff store unavailable"),
            )
        }
        if (bindingStore != null) {
            val wiring = createProductionPhoneHandoff(
                runtime = phone,
                state = state,
                bindingStore = bindingStore,
                headerCache = UpstreamHeaderCachePort,
                capabilities = productionProviderCapabilityLookup(),
                scope = ioScope,
                contextForTarget = { target -> phoneConsentContext(appContext, state, target) },
                playerObserver = playerController,
            )
            phoneHandoffBackend = wiring.backend
            handoffBackendDeferred.complete(wiring.backend)
            mainScope.launch { wiring.backend.status.collect { lockscreen?.onHandoffStatus(it.status) } }
        }
        val activeController = PhoneHostActiveController(
            phone = phone,
            onHostEligible = { phoneHostEligible = it },
            onDiscoveryActive = { discoveryHints.setActive(it) },
        )
        fun updateActive(pairedCount: Int) {
            val resumed = foregroundOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            activeController.update(pairedCount, resumed)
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
                Lifecycle.Event.ON_RESUME -> {
                    foregroundOwner.resumed(activity)
                    refreshConsentHostEligible()
                    if (receiverHost(activity) != ReceiverHost.OTHER) startSupervisor.ensure()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    foregroundOwner.paused(activity)
                    refreshConsentHostEligible()
                }
                Lifecycle.Event.ON_STOP -> {
                    foregroundOwner.stopped(activity)
                    receiverGate.stopped(activity)
                    refreshConsentHostEligible()
                }
                Lifecycle.Event.ON_DESTROY -> {
                    foregroundOwner.remove(activity)
                    receiverGate.stopped(activity)
                    (activity as? MainActivity)?.let { TvLinkPlayerBridge.detachHost(it) }
                    activities.remove(activity)
                    refreshConsentHostEligible()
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
        refreshConsentHostEligible()
        if (host != ReceiverHost.OTHER) accountResume.eligibleStarted()
        receiverGate.started(activity, host, receiverAuthorized(host))
        // The gate latches after one request; make sure a service actually attaches.
        if (host != ReceiverHost.OTHER) startSupervisor.ensure()
    }

    private fun refreshConsentHostEligible() {
        consentHostEligible = runtimeRole == TvLinkUiRole.TV &&
            receiverAuthorization.current() != null &&
            accountAuthorized() &&
            activities.keys.any {
                receiverHost(it) != ReceiverHost.OTHER &&
                    it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
    }

    private fun tvConsentContext(
        state: ObservedTvLinkState,
        session: ReceiverSessionTransport,
    ): ProfileBindingSessionContext? {
        val account = try {
            DataStoreHelper.getCurrentAccount()
        } catch (_: Throwable) {
            null
        } ?: return null
        val localId = try {
            val keyId = state.localKeyId()
            try {
                keyId.joinToString("") { byte -> "%02x".format(byte) }
            } finally {
                keyId.fill(0)
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        val profile = ProfileSnapshot(
            accountKeyIndex = account.keyIndex,
            profileName = account.name,
            locked = account.lockPin != null,
        )
        val authorized = try {
            receiverAuthorization.current() != null && accountAuthorized()
        } catch (_: Throwable) {
            false
        }
        val pinned = try {
            state.peer(session.authenticatedPeerId) != null
        } catch (_: Throwable) {
            false
        }
        return ProfileBindingSessionContext(
            authenticatedPeerId = session.authenticatedPeerId,
            localDeviceId = localId,
            sessionToken = session.sessionToken,
            sessionGeneration = session.sessionGeneration,
            pinned = pinned,
            authenticated = session.isLive(),
            playGranted = session.authorizePlay(),
            eligibleLocalHost = consentHostEligible,
            localAuthorized = authorized,
            localProfile = profile,
            localDeviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV",
        )
    }

    private fun phoneConsentContext(
        context: Context,
        state: ObservedTvLinkState,
        target: TvLinkPhoneTarget,
    ): ProfileBindingSessionContext? {
        val account = try {
            DataStoreHelper.getCurrentAccount()
        } catch (_: Throwable) {
            null
        } ?: return null
        val localId = try {
            val keyId = state.localKeyId()
            try {
                keyId.joinToString("") { byte -> "%02x".format(byte) }
            } finally {
                keyId.fill(0)
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        val peer = try {
            state.peer(target.peerId)
        } catch (_: Throwable) {
            null
        } ?: return null
        return ProfileBindingSessionContext(
            authenticatedPeerId = target.peerId,
            localDeviceId = localId,
            sessionToken = target.sessionToken,
            sessionGeneration = target.sessionGeneration,
            pinned = true,
            authenticated = true,
            playGranted = peer.grants.contains("play"),
            eligibleLocalHost = phoneHostEligible,
            localAuthorized = accountAuthorized(),
            localProfile = ProfileSnapshot(
                accountKeyIndex = account.keyIndex,
                profileName = account.name,
                locked = account.lockPin != null,
            ),
            localDeviceName = TvLinkDeviceName.phone(context),
        )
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

    private fun progressProfileAuthorized(
        bindingStore: ProfileBindingStore?,
        peerId: String,
        profile: String,
        isTv: Boolean,
    ): Boolean = try {
        val binding = bindingStore?.bindingFor(peerId) ?: return false
        val account = DataStoreHelper.getCurrentAccount() ?: return false
        if (account.lockPin != null || profile != account.keyIndex.toString()) return false
        if (isTv) {
            binding.tvAccountKeyIndex == account.keyIndex && binding.tvProfileName == account.name
        } else {
            binding.phoneAccountKeyIndex == account.keyIndex && binding.phoneProfileName == account.name
        }
    } catch (_: Throwable) {
        false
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
        consentHostEligible = false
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

    internal class ForegroundOwner : LifecycleOwner {
        override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this).apply {
            currentState = Lifecycle.State.CREATED
        }
        private val started = HashSet<Any>()
        private val resumedSet = HashSet<Any>()

        fun started(activity: Any) {
            started += activity
            update()
        }

        fun resumed(activity: Any) {
            started += activity
            resumedSet += activity
            update()
        }

        fun paused(activity: Any) {
            resumedSet -= activity
            update()
        }

        fun stopped(activity: Any) {
            started -= activity
            resumedSet -= activity
            update()
        }

        fun remove(activity: Any) {
            started -= activity
            resumedSet -= activity
            update()
        }

        private fun update() {
            val target = when {
                resumedSet.isNotEmpty() -> Lifecycle.State.RESUMED
                started.isNotEmpty() -> Lifecycle.State.STARTED
                else -> Lifecycle.State.CREATED
            }
            if (lifecycle.currentState != target) lifecycle.currentState = target
        }
    }
}

/** Shared lifecycle edge wiring used by TvLink.mountRuntime and lifecycle regressions. */
internal class PhoneHostActiveController(
    private val phone: TvLinkPhoneRuntime,
    private val onHostEligible: (Boolean) -> Unit,
    private val onDiscoveryActive: (Boolean) -> Unit,
) {
    private var wasResumed = false

    fun update(pairedCount: Int, resumed: Boolean) {
        onHostEligible(resumed)
        onDiscoveryActive(resumed && pairedCount > 0)
        phone.setPairedPeerCount(pairedCount)
        if (resumed) {
            phone.setForeground(true)
        } else if (wasResumed) {
            phone.setForeground(false)
        }
        wasResumed = resumed
    }
}
