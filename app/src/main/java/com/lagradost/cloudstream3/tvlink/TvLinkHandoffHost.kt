package com.lagradost.cloudstream3.tvlink

import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvAction
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvController
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/* ---------- Pure, unit-tested rules ---------- */

/** Safe diagnostic for a swallowed runtime/executor failure: operation name and exception class only. */
internal fun logHostFailure(operation: String, error: Throwable) {
    TvLinkLog.log("consent-host op=$operation error=${error.javaClass.simpleName}")
}

/** What the consent layer talks to. Calls may arrive on main; implementations never block it. */
internal interface ConsentUiPort {
    val state: StateFlow<ProfileBindingConsentUiState>

    /** Bumps whenever a prompt was terminally dismissed locally after a failure. */
    val revision: StateFlow<Int>

    /** [state] with locally failed (dismissed) prompts replaced by Idle. */
    fun visible(raw: ProfileBindingConsentUiState): ProfileBindingConsentUiState
    fun promptRendered(requestId: String, resumed: Boolean)
    fun allow(requestId: String)
    fun cancel(requestId: String)

    /**
     * Binds the displayed prompt to its exact owner once, when it is shown. The UI then acts only
     * through the returned handle; null means no live owner, so nothing can be acted on.
     */
    fun bind(requestId: String): ConsentHandle?
}

/** Owner-bound UI handle: never re-resolves an owner by request id at call time. */
internal interface ConsentHandle {
    fun rendered(resumed: Boolean)
    fun allow()
    fun cancel()
}

/**
 * Queues every callback on [executor] (the runtime IO owner), so no disk or socket work runs on main.
 *
 * Each callback is bound to the exact owner [O] captured by [ownerOf] when the user acted (for TV this is
 * the whole [TvLinkOwnedPrompt]: request + session token + generation). A request id with no current owner
 * is stale and dropped. An executor rejection or runtime exception is logged safely (operation + class),
 * the exact owner is dismissed locally so no prompt stays pending, and [onFailed] runs for runtime cleanup.
 */
internal class ExecutorConsentPort<O : Any>(
    override val state: StateFlow<ProfileBindingConsentUiState>,
    private val executor: Executor,
    private val ownerOf: (requestId: String) -> O?,
    private val onRendered: (owner: O, resumed: Boolean) -> Unit = { _, _ -> },
    private val onAllow: (owner: O) -> Unit,
    private val onCancel: (owner: O) -> Unit,
    private val onFailed: (owner: O, operation: String) -> Unit = { _, _ -> },
) : ConsentUiPort {
    private val dismissed = java.util.Collections.synchronizedSet(LinkedHashSet<O>())
    private val mutableRevision = MutableStateFlow(0)
    override val revision: StateFlow<Int> = mutableRevision

    override fun visible(raw: ProfileBindingConsentUiState): ProfileBindingConsentUiState {
        val prompt = (raw as? ProfileBindingConsentUiState.Prompt)?.prompt ?: return raw
        val owner = ownerOf(prompt.requestId) ?: return raw
        return if (dismissed.contains(owner)) ProfileBindingConsentUiState.Idle else raw
    }

    override fun promptRendered(requestId: String, resumed: Boolean) {
        bind(requestId)?.rendered(resumed)
    }

    override fun allow(requestId: String) {
        bind(requestId)?.allow()
    }

    override fun cancel(requestId: String) {
        bind(requestId)?.cancel()
    }

    override fun bind(requestId: String): ConsentHandle? {
        val owner = ownerOf(requestId) ?: return null // stale: prompt already replaced or gone
        return object : ConsentHandle {
            override fun rendered(resumed: Boolean) = queue("promptRendered", owner) { onRendered(it, resumed) }
            override fun allow() = queue("allow", owner) { onAllow(it) }
            override fun cancel() = queue("cancel", owner) { onCancel(it) }
        }
    }

    private fun queue(operation: String, owner: O, action: (O) -> Unit) {
        try {
            executor.execute {
                try {
                    action(owner)
                } catch (error: Throwable) {
                    fail(owner, operation, error)
                }
            }
        } catch (error: Throwable) {
            fail(owner, operation, error)
        }
    }

    private fun fail(owner: O, operation: String, error: Throwable) {
        logHostFailure(operation, error)
        synchronized(dismissed) {
            dismissed.add(owner)
            while (dismissed.size > MAX_DISMISSED) dismissed.remove(dismissed.first())
        }
        mutableRevision.value = mutableRevision.value + 1
        try {
            onFailed(owner, operation)
        } catch (cleanup: Throwable) {
            logHostFailure("$operation-cleanup", cleanup)
        }
    }

    private companion object {
        const val MAX_DISMISSED = 8
    }
}

/** Maps the owned prompt to the UI component's prompt model. */
internal fun ProfileConsentPrompt.toUi(): BindingConsentPrompt = BindingConsentPrompt(
    requestId = requestId,
    phoneProfile = phoneProfile,
    tvName = tvName,
    tvProfile = tvProfile,
    role = when (role) {
        ProfileConsentRole.PHONE -> BindingConsentRole.PHONE
        ProfileConsentRole.TV -> BindingConsentRole.TV
    },
    phoneName = phoneName,
)

/**
 * The prompt to show, or null. Only the runtime's own pending Prompt for this device's role is
 * shown, and only while the host is RESUMED and eligible (so never on the account selector or in
 * the background). Modal only while pending.
 */
internal fun consentPromptToShow(
    state: ProfileBindingConsentUiState,
    role: BindingConsentRole,
    resumed: Boolean,
    eligible: Boolean,
): BindingConsentPrompt? {
    if (!resumed || !eligible) return null
    val prompt = (state as? ProfileBindingConsentUiState.Prompt)?.prompt?.toUi() ?: return null
    return prompt.takeIf { it.role == role }
}

/** true = rendered while resumed, false = rendered but not resumed (hide), null = not laid out yet. */
internal fun renderReport(laidOut: Boolean, resumed: Boolean): Boolean? =
    if (!laidOut) null else resumed

/** Session end clears the picker, Playing, Declined and plain failures; Sending and an offered fallback wait for the backend. */
internal fun shouldClearOnSessionEnd(state: com.lagradost.cloudstream3.tvlink.handoff.HandoffUiState): Boolean {
    val status = state.status
    return when {
        state.picker != null -> true
        status is TvHandoffStatus.Sending -> false
        status is TvHandoffStatus.CantPlay -> false
        else -> state.visible
    }
}

/**
 * Tells the runtime when what the host can show changes (lifecycle, account, authorization), so a pending
 * prompt that is no longer visible is hidden/failed by the runtime rather than left waiting. Fires only on
 * a real change of (resumed, eligible); a rejected or failing notify is logged safely (operation + class).
 */
internal class HostStateNotifier(private val notify: () -> Boolean) {
    private var last: Pair<Boolean, Boolean>? = null

    fun onChanged(resumed: Boolean, eligible: Boolean) {
        val now = resumed to eligible
        if (now == last) return
        // Remember the state only once the runtime accepted it, so a failed notify is retried.
        try {
            if (notify()) {
                last = now
            } else {
                TvLinkLog.log("consent-host op=hostStateChanged error=NotAccepted")
            }
        } catch (error: Throwable) {
            logHostFailure("hostStateChanged", error)
        }
    }
}

/** How often the TV host re-reads non-observable eligibility (account, authorization) while mounted. */
internal const val ELIGIBILITY_POLL_MILLIS = 500L

/** Adds [action] unless one is already registered; returns whether it was added. */
internal fun registerOnce(actions: MutableList<VideoClickAction>, action: SendToTvAction): Boolean =
    synchronized(actions) {
        if (actions.any { it is SendToTvAction }) false else actions.add(action)
    }

/* ---------- Compose host ---------- */

internal class PhoneHandoffParts(
    val controller: SendToTvController,
    val consent: ConsentUiPort?,
)

@Composable
internal fun TvLinkHandoffHostContent(
    activity: ComponentActivity,
    role: TvLinkUiRole,
    phone: PhoneHandoffParts?,
    tvOwnedPrompt: StateFlow<TvLinkOwnedPrompt?>?,
) {
    var resumed by remember { mutableStateOf(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    val port = if (role == TvLinkUiRole.TV) null else phone?.consent
    val rawState by (port?.state ?: IDLE_STATE).collectAsState()
    val revision by (port?.revision ?: IDLE_REVISION).collectAsState()
    val consentState = remember(rawState, revision, port) { port?.visible(rawState) ?: rawState }
    val uiRole = if (role == TvLinkUiRole.TV) BindingConsentRole.TV else BindingConsentRole.PHONE
    val ownedPrompt by (tvOwnedPrompt ?: IDLE_OWNED_PROMPT).collectAsState()
    // Account/authorization are not observable: re-read them while mounted so visibility is never stale.
    var tvEligible by remember { mutableStateOf(role == TvLinkUiRole.TV && TvLink.consentUiEligible(activity)) }
    if (role == TvLinkUiRole.TV) {
        val notifier = remember { HostStateNotifier { TvLink.tvConsentActions()?.hostStateChanged() == true } }
        LaunchedEffect(activity) {
            while (true) {
                tvEligible = TvLink.consentUiEligible(activity)
                delay(ELIGIBILITY_POLL_MILLIS)
            }
        }
        LaunchedEffect(resumed, tvEligible) { notifier.onChanged(resumed, tvEligible) }
        DisposableEffect(activity) { onDispose { notifier.onChanged(resumed = false, eligible = false) } }
    }
    val eligible = if (role == TvLinkUiRole.TV) tvEligible && resumed else resumed
    val prompt = if (role == TvLinkUiRole.TV) {
        if (!resumed || !eligible) null else ownedPrompt?.prompt?.takeIf { it.role == BindingConsentRole.TV }
    } else {
        consentPromptToShow(consentState, uiRole, resumed, eligible)
    }

    val remoteName by com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteHost.tvName.collectAsState()
    val remoteAvailable = role == TvLinkUiRole.PHONE && TvLink.phoneRemote != null
    val showRemote = role == TvLinkUiRole.PHONE && resumed &&
        com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteVisibility.visible(
            userRequestedOpen = remoteName != null,
            tvLinkAvailable = remoteAvailable,
        )
    if (role == TvLinkUiRole.PHONE && remoteName != null && !remoteAvailable) {
        LaunchedEffect(Unit) { com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteHost.close() }
    }
    if (showRemote) {
        com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteDialog(
            tvName = remoteName ?: "TV",
            onDismiss = com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteHost::close,
        )
    }
    val localPlayerOpen by TvLinkLocalPlayer.open.collectAsState()
    val barLayout by com.lagradost.cloudstream3.tvlink.player.TvLinkPhoneBarLayout.state.collectAsState()
    var hostBottomPx by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val barVisibleForActivity = role == TvLinkUiRole.PHONE &&
        barLayout.visible && barLayout.owner?.get() === activity
    val extraBottomPx = if (barVisibleForActivity) {
        val basePx = with(density) { 12.dp.roundToPx() }
        val gapPx = with(density) { 8.dp.roundToPx() }
        val safeBottomPx = WindowInsets.safeDrawing.getBottom(density)
        com.lagradost.cloudstream3.tvlink.HandoffCardPlacement.extraBottomPaddingPx(
            hostBottomPx = hostBottomPx,
            barTopPx = barLayout.topInWindowPx,
            safeBottomPx = safeBottomPx,
            basePaddingPx = basePx,
            gapPx = gapPx,
        )
    } else 0
    val extraBottomDp = with(density) { extraBottomPx.toDp() }
    Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
        hostBottomPx = coordinates.positionInWindow().y.roundToInt() + coordinates.size.height
    }) {
        phone?.let { parts ->
            val ui by parts.controller.state.collectAsState()
            Box(modifier = Modifier.align(Alignment.BottomCenter)) {
                TvLinkHandoffOverlay(
                    state = ui,
                    onChoose = parts.controller::choose,
                    onPlayHere = parts.controller::playHere,
                    onRetry = parts.controller::retry,
                    onClear = parts.controller::clear,
                    mediaBarShowsPlayback = barVisibleForActivity,
                    localPlayerOpen = localPlayerOpen,
                    modifier = Modifier.padding(bottom = extraBottomDp),
                )
            }
        }
        if (proofOwned(prompt, ownedPrompt, uiRole)) {
            val owned = ownedPrompt
            if (owned != null) OwnedConsentLayer(owned, TvLink.tvConsentActions(), resumed)
        } else if (prompt != null && port != null) {
            ConsentLayer(prompt, port, resumed)
        }
    }
}

private fun proofOwned(
    prompt: BindingConsentPrompt?,
    owned: TvLinkOwnedPrompt?,
    role: BindingConsentRole,
): Boolean = role == BindingConsentRole.TV && prompt != null && owned != null &&
    owned.prompt.requestId == prompt.requestId

@Composable
private fun ConsentLayer(prompt: BindingConsentPrompt, port: ConsentUiPort, resumed: Boolean) {
    var laidOut by remember(prompt.requestId) { mutableStateOf(false) }
    // Bound once when this prompt is shown; later taps never re-resolve an owner by request id.
    val handle = remember(prompt.requestId, port) { port.bind(prompt.requestId) }
    // Report "rendered" only after the owned prompt is laid out AND the host is RESUMED.
    LaunchedEffect(prompt.requestId, laidOut, resumed) {
        renderReport(laidOut, resumed)?.let { handle?.rendered(it) }
    }
    DisposableEffect(prompt.requestId) {
        onDispose { handle?.rendered(false) }
    }
    Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { laidOut = true }) {
        TvLinkBindingConsent(
            prompt = prompt,
            onAllow = { handle?.allow() },
            onCancel = { handle?.cancel() },
        )
    }
}

@Composable
private fun OwnedConsentLayer(
    owned: TvLinkOwnedPrompt,
    port: TvLinkReceiverSessionPort?,
    resumed: Boolean,
) {
    val handle = owned.handle
    var laidOut by remember(handle) { mutableStateOf(false) }
    LaunchedEffect(handle, laidOut, resumed) {
        renderReport(laidOut, resumed)?.let { port?.promptRendered(handle, it) }
    }
    DisposableEffect(handle) {
        onDispose { port?.promptRendered(handle, false) }
    }
    Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { laidOut = true }) {
        TvLinkBindingConsent(
            prompt = owned.prompt,
            onAllow = { port?.tvOk(handle) },
            onCancel = { port?.tvCancel(handle) },
        )
    }
}

private val IDLE_STATE: StateFlow<ProfileBindingConsentUiState> =
    MutableStateFlow(ProfileBindingConsentUiState.Idle)
private val IDLE_OWNED_PROMPT: StateFlow<TvLinkOwnedPrompt?> = MutableStateFlow(null)
private val IDLE_REVISION: StateFlow<Int> = MutableStateFlow(0)

/* ---------- Attach / lifecycle ---------- */

/**
 * Mounts consent and handoff UI over authorized Main (including normal Settings) and TV Link
 * Settings. One ComposeView per live activity, added to the content root on START (after the
 * activity set its own content) and removed on DESTROY. The shared phone controller and the
 * single SendToTvAction live for the process and hold no Activity.
 */
internal object TvLinkHandoffHost {
    private val mounted = WeakHashMap<ComponentActivity, ComposeView>()
    private val playerCallbacks = WeakHashMap<ComponentActivity, FragmentManager.FragmentLifecycleCallbacks>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val consentExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-host-consent").apply { isDaemon = true }
    }
    private val phonePartsFlow = MutableStateFlow<PhoneHandoffParts?>(null)
    private var phoneStarted = false

    /** Main thread. Idempotent per activity. */
    fun attach(activity: ComponentActivity, role: TvLinkUiRole) {
        if (mounted.containsKey(activity)) return
        val view = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CloudStreamThemeAppSettings {
                    val parts by phonePartsFlow.collectAsState()
                    TvLinkHandoffHostContent(
                        activity = activity,
                        role = role,
                        phone = if (role == TvLinkUiRole.PHONE) parts else null,
                        tvOwnedPrompt = if (role == TvLinkUiRole.TV) TvLink.receiverOwnedPrompt else null,
                    )
                }
            }
        }
        mounted[activity] = view
        if (role == TvLinkUiRole.PHONE) {
            val fm = (activity as? FragmentActivity)?.supportFragmentManager
            if (fm != null) {
                val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentViewCreated(
                        fm: FragmentManager,
                        f: Fragment,
                        v: android.view.View,
                        savedInstanceState: android.os.Bundle?,
                    ) {
                        if (f is GeneratorPlayer) TvLinkLocalPlayer.onPlayerOpened(activity, f)
                    }

                    override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                        if (f is GeneratorPlayer) TvLinkLocalPlayer.onPlayerClosed(activity, f)
                    }

                    override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
                        if (f is GeneratorPlayer) TvLinkLocalPlayer.onPlayerClosed(activity, f)
                    }
                }
                fm.registerFragmentLifecycleCallbacks(callbacks, true)
                playerCallbacks[activity] = callbacks
                fun scan(fragment: Fragment) {
                    if (fragment is GeneratorPlayer) TvLinkLocalPlayer.onPlayerOpened(activity, fragment)
                    fragment.childFragmentManager.fragments.forEach(::scan)
                }
                fm.fragments.forEach(::scan)
            }
        }
        activity.lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_START -> ensureMounted(activity)
                    Lifecycle.Event.ON_DESTROY -> {
                        detach(activity)
                        source.lifecycle.removeObserver(this)
                    }
                    else -> Unit
                }
            }
        })
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) ensureMounted(activity)
        if (role == TvLinkUiRole.PHONE) startPhoneOnce()
    }

    internal fun hasPhoneController(): Boolean = phonePartsFlow.value != null

    internal fun startPlayChoice(peerId: String, request: SendToTvRequest): Boolean {
        val controller = phonePartsFlow.value?.controller ?: return false
        controller.beginForPeer(peerId, request)
        return true
    }

    private fun ensureMounted(activity: ComponentActivity) {
        val view = mounted[activity] ?: return
        if (view.parent != null) return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.BOTTOM,
            ),
        )
    }

    private fun detach(activity: ComponentActivity) {
        playerCallbacks.remove(activity)?.let { callbacks ->
            (activity as? FragmentActivity)?.supportFragmentManager
                ?.unregisterFragmentLifecycleCallbacks(callbacks)
        }
        TvLinkLocalPlayer.clearHost(activity)
        val view = mounted.remove(activity) ?: return
        view.disposeComposition()
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun startPhoneOnce() {
        if (phoneStarted) return
        phoneStarted = true
        appScope.launch {
            val backend = try {
                TvLink.awaitHandoffBackend()
            } catch (error: Throwable) {
                logHostFailure("awaitHandoffBackend", error)
                return@launch // runtime failed to initialize: no Send to TV
            }
            val controller = SendToTvController(backend, appScope, playHere = ::playHereLocally)
            registerOnce(VideoClickActionHolder.allVideoClickActions, SendToTvAction(controller))
            val phoneBackend = backend as? TvLinkPhoneHandoff
            val consent = phoneBackend?.let { b ->
                ExecutorConsentPort(
                    state = b.consentState,
                    executor = consentExecutor,
                    ownerOf = { id -> b.promptOwner(id) },
                    onAllow = { op -> op.allow() },
                    onCancel = { op -> op.cancel() },
                    // Callback failed (also a failed cancel): always end the exact operation once,
                    // log a refused cleanup, and clear any Sending card.
                    onFailed = { op, _ ->
                        if (!op.cancel()) TvLinkLog.log("consent-host op=cleanupPhoneCancel error=NotAccepted")
                        appScope.launch { controller.clear() }
                    },
                )
            }
            phonePartsFlow.value = PhoneHandoffParts(controller, consent)
            // Session end clears the card; backend Idle updates are deliberately ignored by the controller.
            launch {
                TvLink.phoneState.collect { state ->
                    if (state.status != TvLinkPhoneStatus.READY && shouldClearOnSessionEnd(controller.state.value)) {
                        controller.clear()
                    }
                }
            }
        }
    }

    /** Explicit "Play here": replays the held, already-resolved links in the in-app player. */
    private fun playHereLocally(request: SendToTvRequest) {
        // Explicit local fallback consumes actor state (never automatic); UI projection is already idle.
        TvLink.currentPhoneHandoff()?.playHere(request)
        val activity = CommonActivity.activity as? FragmentActivity
        val navHost = activity?.supportFragmentManager?.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
        var generator: RemoteLinkGenerator? = null
        var args: android.os.Bundle? = null
        var started = false
        try {
            if (navHost != null) {
                // Generator exists only for this explicit tap; the finally always releases it unless
                // navigation was accepted (the player then owns it).
                generator = RemoteLinkGenerator(listOf(request.episode), request.links, request.subtitles)
                args = GeneratorPlayer.newInstance(generator, 0)
                navHost.navController.navigate(
                    R.id.global_to_navigation_player,
                    args,
                    NavOptions.Builder().setPopUpTo(R.id.navigation_player, inclusive = true, saveState = false).build(),
                )
                started = navHost.navController.currentDestination?.id == R.id.navigation_player
            }
        } catch (error: Exception) {
            logHostFailure("playHere", error)
        } finally {
            if (!started) {
                GeneratorPlayer.discardUnconsumed(args)
                PlayerRemotePort.clearForcedInitialLink(generator)
            }
        }
        if (!started) {
            if (navHost == null) TvLinkLog.log("consent-host op=playHere error=NoNavHost")
            // The card is already cleared; say plainly that nothing started.
            activity?.let { android.widget.Toast.makeText(it.applicationContext, PLAY_HERE_FAILED, android.widget.Toast.LENGTH_LONG).show() }
        }
    }
}

internal const val PLAY_HERE_FAILED = "Couldn't play here"

/** Request id of the pending Prompt, if any. */
internal fun ProfileBindingConsentUiState.pendingRequestId(): String? =
    (this as? ProfileBindingConsentUiState.Prompt)?.prompt?.requestId
