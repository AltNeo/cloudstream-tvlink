package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.PhoneLiveHandoffAdapter
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shared production wiring for the phone handoff backend. Both the Android app bootstrap and
 * production-wired loopback tests use this exact factory so transport/session wrappers are never
 * bypassed. The current inbound branch passes the runtime's sealed wrapper to the backend as-is;
 * that behavior is intentionally preserved until a red test proves the inbound drop.
 */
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
    )
    scope.launch {
        runtime.incoming.collect { event ->
            val context = contextForTarget(event.target)
            if (context == null) {
                TvLinkFailureLog.log("phone-inbound-context", IllegalStateException())
                try {
                    backend.onSessionDisconnected()
                    backend.updateTargets(emptyList())
                } catch (cleanupError: Throwable) {
                    TvLinkFailureLog.log("phone-inbound-context-clear", cleanupError)
                }
            } else {
                try {
                    backend.deliverMessage(event.message, context)
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("phone-consent-inbound", error)
                    try {
                        backend.onSessionDisconnected()
                        backend.updateTargets(emptyList())
                    } catch (cleanupError: Throwable) {
                        TvLinkFailureLog.log("phone-consent-inbound-clear", cleanupError)
                    }
                }
            }
        }
    }
    scope.launch {
        while (true) {
            delay(250L)
            try {
                backend.checkTimeouts()
            } catch (error: Throwable) {
                TvLinkFailureLog.log("phone-consent-timeout", error)
                try {
                    backend.onSessionDisconnected()
                    backend.updateTargets(emptyList())
                } catch (cleanupError: Throwable) {
                    TvLinkFailureLog.log("phone-consent-timeout-clear", cleanupError)
                }
            }
        }
    }
    scope.launch {
        runtime.targets.collect { targets ->
            try {
                val mapped = targets.map { target ->
                    val peer = state.peer(target.peerId)
                    TvTarget(
                        peerId = target.peerId,
                        name = peer?.name?.takeIf { it.isNotBlank() } ?: "TV",
                        ready = true,
                        playGranted = peer?.grants?.contains("play") == true,
                    )
                }
                backend.updateTargets(mapped)
                if (targets.isEmpty()) {
                    backend.onSessionDisconnected()
                } else {
                    backend.onSessionChanged(adapter.currentSession())
                }
            } catch (error: Throwable) {
                TvLinkFailureLog.log("phone-consent-targets", error)
                try {
                    backend.updateTargets(emptyList())
                    backend.onSessionDisconnected()
                } catch (cleanupError: Throwable) {
                    TvLinkFailureLog.log("phone-consent-targets-clear", cleanupError)
                }
            }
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
): TvLinkReceiverSessionPort = TvLinkReceiverSessionPort(
    store = bindingStore,
    launcher = launcher,
    contextProvider = contextProvider,
    onConsentState = onConsentState,
)
