package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.WireMapper
import com.lagradost.cloudstream3.tvlink.handoff.isPhoneResumePositionEligible
import com.lagradost.cloudstream3.tvlink.handoff.PhoneResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.UpstreamPhoneResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.TvHostKind
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionWriter
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.player.PhonePlayerObserver
import com.lagradost.cloudstream3.tvlink.player.PlayerRuntimeSessionSync
import com.lagradost.cloudstream3.tvlink.player.PlayerSessionCoordinator
import com.lagradost.cloudstream3.tvlink.player.toPlayerRemoteSession
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingPhoneBackend
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingPhoneResolver
import com.lagradost.cloudstream3.tvlink.cw.CwResolvedPlayback
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvHook
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal class ProductionPhoneHandoffWiring(
    val adapter: PhoneLiveHandoffAdapter,
    val backend: TvLinkPhoneHandoff,
)

internal fun createProductionPhoneHandoff(
    runtime: TvLinkPhoneRuntime,
    state: ObservedTvLinkState,
    bindingStore: ProfileBindingStore,
    headerCache: HeaderCachePort,
    capabilities: ProviderCapabilityLookup,
    scope: CoroutineScope,
    contextForTarget: (TvLinkPhoneTarget) -> ProfileBindingSessionContext?,
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    phoneResumePositionStore: PhoneResumePositionStore = UpstreamPhoneResumePositionStore,
    playerObserver: PhonePlayerObserver? = null,
    cwHasExtension: (String) -> Boolean = ContinueWatchingPhoneBackend::hasExtension,
    cwLoadResponse: suspend (String, String) -> LoadResponse? = ContinueWatchingPhoneBackend::loadResponse,
    cwResolvePlayback: suspend (LoadResponse, ResultEpisode) -> CwResolvedPlayback? =
        ContinueWatchingPhoneBackend::resolvePlayback,
): ProductionPhoneHandoffWiring {
    val adapter = PhoneLiveHandoffAdapter(runtime) { target -> contextForTarget(target) }
    val backend = TvLinkPhoneHandoff(
        sessionPort = adapter,
        transport = adapter,
        headerCache = headerCache,
        capabilities = capabilities,
        bindingStore = bindingStore,
        clockMillis = clockMillis,
        ioDispatcher = ioDispatcher,
        effectScope = scope,
        reconnectSaved = { peerId -> runtime.reconnectSaved(peerId) },
        phoneResumePositionStore = phoneResumePositionStore,
    )
    TvLinkPhoneBridge.installHandoff(backend)
    scope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { backend.close() }
    val playerSessions = PlayerSessionCoordinator(playerObserver, log = { TvLinkLog.log(it) })
    val playerSync = PlayerRuntimeSessionSync(playerSessions) { runtime.targets.value }
    val cwResolver = ContinueWatchingPhoneResolver(
        sendResult = { target, result ->
            runtime.sendContinueWatchingResult(
                result,
                target.peerId,
                target.sessionToken,
                target.sessionGeneration,
            )
        },
        sendHandoff = { peerId, request -> backend.send(peerId, request) },
        currentTarget = { runtime.targets.value.firstOrNull() },
        profileFor = { target -> contextForTarget(target)?.localProfile },
        hasExtension = cwHasExtension,
        loadResponse = cwLoadResponse,
        resolvePlayback = cwResolvePlayback,
        prefetchHandoff = { target, request, sendRequest ->
            val context = contextForTarget(target) ?: return@ContinueWatchingPhoneResolver false
            val live = runtime.targets.value.firstOrNull()
            if (live == null || live.peerId != target.peerId ||
                live.sessionToken != target.sessionToken ||
                live.sessionGeneration != target.sessionGeneration ||
                !context.canSendWithBinding()
            ) return@ContinueWatchingPhoneResolver false
            val binding = bindingStore.bindingFor(target.peerId)
                ?: return@ContinueWatchingPhoneResolver false
            val phoneProfile = context.localProfile ?: return@ContinueWatchingPhoneResolver false
            if (phoneProfile.locked ||
                binding.phoneAccountKeyIndex != phoneProfile.accountKeyIndex ||
                binding.phoneProfileName != phoneProfile.profileName
            ) return@ContinueWatchingPhoneResolver false
            val header = sendRequest.headerOverride
                ?: return@ContinueWatchingPhoneResolver false
            val stored = try { phoneResumePositionStore.read(sendRequest.episode.id) } catch (_: Throwable) { null }
            val episode = if (stored != null && isPhoneResumePositionEligible(stored.position, stored.duration)) {
                sendRequest.episode.copy(position = stored.position, duration = stored.duration)
            } else {
                sendRequest.episode.copy(position = 0L)
            }
            val raw = WireMapper.map(
                header = header,
                episode = episode,
                links = sendRequest.links,
                capabilities = capabilities,
                subtitles = sendRequest.subtitles,
                siblings = sendRequest.siblings,
            )
            val mapped = try { WireMapper.fitBody(raw) } catch (_: Throwable) {
                return@ContinueWatchingPhoneResolver false
            }
            if (mapped.links.isEmpty()) return@ContinueWatchingPhoneResolver false
            val handoff = Handoff(
                id = ProfileBindingStore.newBindingId(),
                leaseGen = 0L,
                profile = ProfileBindingRef(
                    phoneAccountKeyIndex = binding.phoneAccountKeyIndex,
                    tvAccountKeyIndex = binding.tvAccountKeyIndex,
                    bindingId = binding.bindingId,
                ),
                header = mapped.header,
                episode = mapped.episode,
                siblings = mapped.siblings.takeIf { it.isNotEmpty() },
                links = mapped.links,
                subs = mapped.subs,
                preferredLink = mapped.preferredLink,
                startPositionMs = mapped.episode.position,
                correlationId = request.requestId,
            )
            runtime.sendHandoffBlocking(
                handoff,
                target.peerId,
                context.localDeviceId,
                target.sessionToken,
                target.sessionGeneration,
            )
        },
        clockMs = { System.currentTimeMillis() },
    )
    // All session/lifecycle/profile/target transitions are actor events; no timers outside actor.
    scope.launch {
        runtime.incoming.collect { event ->
            val message = event.message
            if (message is TvLinkPhoneInbound.PlayerSnapshot) {
                playerSync.onSnapshot(event.target, message.snapshot)
                return@collect
            }
            if (message is TvLinkPhoneInbound.ContinueWatchingRequest) {
                val current = runtime.targets.value.firstOrNull()
                val target = event.target
                if (current != null && current.peerId == target.peerId &&
                    current.sessionToken == target.sessionToken &&
                    current.sessionGeneration == target.sessionGeneration
                ) {
                    cwResolver.onRequest(scope, target, message.request)
                }
                return@collect
            }
            if (message is TvLinkPhoneInbound.ContinueWatchingCancel) {
                cwResolver.onCancel(event.target, message.cancel)
                return@collect
            }
            val context = contextForTarget(event.target)
            if (context == null) {
                backend.onSessionDisconnected()
            } else {
                backend.deliverMessage(message, context)
            }
        }
    }
    scope.launch {
        while (true) {
            kotlinx.coroutines.delay(100L)
            backend.checkTimeouts()
        }
    }
    scope.launch {
        runtime.targets.collect { live ->
            // Re-read runtime.targets.value inside: a stale captured emission (especially an old
            // null) must not disconnect a newer live session.
            playerSync.onTargetsEmitted(live)
            val liveByPeer = live.associateBy { it.peerId }
            val targets = state.peers().map { peer ->
                val current = liveByPeer[peer.deviceId]
                TvTarget(
                    peerId = peer.deviceId,
                    name = peer.name.takeIf { it.isNotBlank() } ?: "TV",
                    ready = current != null,
                    playGranted = peer.grants.contains("play"),
                    paired = true,
                )
            }
            backend.updateTargets(targets)
            val currentLive = live.firstOrNull()
            val context = currentLive?.let { contextForTarget(it) }
            if (context == null) backend.onSessionDisconnected() else backend.onSessionChanged(context)
        }
    }
    return ProductionPhoneHandoffWiring(adapter, backend)
}

internal fun createProductionTvLauncher(
    bindingStore: ProfileBindingStore,
    hostPort: TvLaunchHostPort,
    headerCacheWriter: HeaderCacheWriter = HeaderCacheWriter(),
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
): TvLauncher = TvLauncher(
    hostPort = hostPort,
    bindingLookup = { peerId -> bindingStore.bindingFor(peerId) },
    headerCacheWriter = headerCacheWriter,
    mainDispatcher = mainDispatcher,
)

internal fun createProductionReceiverSessionPort(
    bindingStore: ProfileBindingStore,
    launcher: TvLauncher,
    contextProvider: (ReceiverSessionTransport) -> ProfileBindingSessionContext?,
    onConsentState: (ReceiverSessionTransport, ProfileBindingConsentUiState) -> Unit = { _, _ -> },
    hostKindProvider: (ReceiverSessionTransport) -> TvHostKind? = { null },
    resumePositionWriter: TvResumePositionWriter = TvResumePositionWriter(),
    onPlayerSessionOpened: (ReceiverSessionTransport) -> Unit = {},
    onPlayerSessionClosed: (ReceiverSessionTransport) -> Unit = {},
    onPlayerCommand: (ReceiverSessionTransport, PlayerCommand) -> Unit = { _, _ -> },
    onPlayerOptionCommand: (ReceiverSessionTransport, PlayerOptionCommand) -> Unit = { _, _ -> },
    onPlayerVolumeCommand: (ReceiverSessionTransport, PlayerVolumeCommand) -> Unit = { _, _ -> },
    onPlayerEpisodeCommand: (ReceiverSessionTransport, PlayerEpisodeCommand) -> Unit = { _, _ -> },
    onRemotePayload: (ReceiverSessionTransport, Any) -> Unit = { _, _ -> },
    continueWatchingHook: ContinueWatchingTvHook? = null,
    phoneNameProvider: (String) -> String? = { null },
): TvLinkReceiverSessionPort = TvLinkReceiverSessionPort(
    store = bindingStore,
    launcher = launcher,
    contextProvider = contextProvider,
    onConsentState = onConsentState,
    hostKindProvider = hostKindProvider,
    resumePositionWriter = resumePositionWriter,
    onPlayerSessionOpened = onPlayerSessionOpened,
    onPlayerSessionClosed = onPlayerSessionClosed,
    onPlayerCommand = onPlayerCommand,
    onPlayerOptionCommand = onPlayerOptionCommand,
    onPlayerVolumeCommand = onPlayerVolumeCommand,
    onPlayerEpisodeCommand = onPlayerEpisodeCommand,
    onRemotePayload = onRemotePayload,
    continueWatchingHook = continueWatchingHook,
    phoneNameProvider = phoneNameProvider,
)
