package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * One TV launch, ended exactly once. Navigation may begin only while the op is still live, and the
 * navigation critical section is short and synchronous (no await/disk/network), so a deadline that
 * loses the race waits at most [SETTLE_WAIT_MS] for its result instead of deferring indefinitely.
 */
class TvLaunchOperation {
    private val state = AtomicInteger(LIVE)
    private val settled = CountDownLatch(1)

    @Volatile
    var accepted: Boolean = false
        private set

    /** Main-thread critical section entry; false when the op already ended. */
    fun beginNavigation(): Boolean = state.compareAndSet(LIVE, NAVIGATING)

    fun settle(navigationAccepted: Boolean) {
        accepted = navigationAccepted
        settled.countDown()
    }

    /** Deadline/disconnect/failure end: true when no navigation had begun, so it can never start. */
    fun end(): Boolean = state.compareAndSet(LIVE, ENDED)

    /** After a lost [end] race: waits briefly for the in-flight navigation result. */
    fun awaitSettled(): Boolean {
        settled.await(SETTLE_WAIT_MS, TimeUnit.MILLISECONDS)
        return accepted
    }

    private companion object {
        const val LIVE = 0
        const val NAVIGATING = 1
        const val ENDED = 2
        const val SETTLE_WAIT_MS = 250L
    }
}

/** Mapper-ready launch request; all links/subtitles are already portable app types. */
data class TvLaunchRequest(
    val handoffId: String,
    val profile: ProfileBindingRef,
    val header: WireHeader,
    val episode: ResultEpisode,
    val links: List<ExtractorLink>,
    val subtitles: List<SubtitleData>,
    val preferredLink: Int? = null,
    val session: TvLaunchSession,
    val authenticatedPeerId: String,
    val operation: TvLaunchOperation = TvLaunchOperation(),
) {
    override fun toString(): String =
        "TvLaunchRequest(handoffIdPresent=${handoffId.isNotBlank()}, episodeId=${episode.id}, " +
            "linkCount=${links.size}, subCount=${subtitles.size}, " +
            "hasPreferred=${preferredLink != null}, peerPresent=${authenticatedPeerId.isNotBlank()})"
}

sealed interface TvLaunchResult {
    val accepted: Boolean
    val handoffId: String

    data class Started(
        override val handoffId: String,
        val episodeId: Int,
    ) : TvLaunchResult {
        override val accepted: Boolean = true

        override fun toString(): String =
            "TvLaunchResult.Started(handoffIdPresent=${handoffId.isNotBlank()}, " +
                "episodeId=$episodeId)"
    }

    data class Rejected(
        override val handoffId: String,
        val reason: HandoffReason,
        val reasonDetail: String? = null,
    ) : TvLaunchResult {
        override val accepted: Boolean = false

        override fun toString(): String =
            "TvLaunchResult.Rejected(handoffIdPresent=${handoffId.isNotBlank()}, " +
                "reason=$reason, hasReasonDetail=${reasonDetail != null})"
    }
}

/**
 * P1.6b TV handoff launcher.
 * Profile-gates before writing the global header cache, rechecks host/profile/live auth after
 * off-main I/O, then navigates on main and reports Started only when navigation is accepted.
 * The caller gates the live authenticated session/pinned play grant before invoking this flow.
 */
class TvLauncher(
    private val hostPort: TvLaunchHostPort,
    private val bindingLookup: (String) -> ProfileBinding?,
    private val headerCacheWriter: HeaderCacheWriter = HeaderCacheWriter(),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val generatorFactory: (TvLaunchRequest) -> RemoteLinkGenerator = { request ->
        RemoteLinkGenerator(
            episodes = listOf(request.episode),
            links = request.links,
            subtitles = request.subtitles,
            preferredLink = request.preferredLink,
        )
    },
) {
    private val launchInFlight = AtomicBoolean(false)
    internal val actorHostPort: TvLaunchHostPort get() = hostPort
    internal val actorHeaderCache: HeaderCacheWriter get() = headerCacheWriter
    internal val actorMainDispatcher: CoroutineDispatcher get() = mainDispatcher

    suspend fun launch(request: TvLaunchRequest): TvLaunchResult {
        if (!launchInFlight.compareAndSet(false, true)) {
            logGate("launch", "busy")
            return rejected(request, HandoffReason.busy)
        }
        var generator: RemoteLinkGenerator? = null
        val started = AtomicBoolean(false)
        try {
            if (request.links.isEmpty()) {
                logGate("launch", "unsupported")
                return rejected(request, HandoffReason.unsupported)
            }
            val initial = withContext(mainDispatcher) {
                hostPort.captureSnapshot(request.authenticatedPeerId)
            }
            if (initial == null) {
                logGate("launch", "initial_snapshot_null")
                return rejected(request, HandoffReason.not_ready)
            }
            val initialCheck = validateHost(initial, request)
            if (initialCheck is CheckFailure) {
                logGate("launch", "initial_validation")
                return rejected(request, initialCheck.reason, initialCheck.detail)
            }

            val target = if (initial.kind == TvLaunchHostKind.SETTINGS) {
                val transitioned = withContext(mainDispatcher) {
                    hostPort.transitionSettingsToMain(initial, request.authenticatedPeerId)
                }
                if (transitioned == null) {
                    logGate("launch", "transition_null")
                    return rejected(request, HandoffReason.not_ready)
                }
                if (transitioned.kind != TvLaunchHostKind.MAIN ||
                    transitioned.instance === initial.instance
                ) {
                    logGate("launch", "transitioned_invalid")
                    return rejected(request, HandoffReason.not_ready)
                }
                val transitionCheck = validateHost(transitioned, request)
                if (transitionCheck is CheckFailure) {
                    logGate("launch", "transition_validation")
                    return rejected(request, transitionCheck.reason, transitionCheck.detail)
                }
                transitioned
            } else {
                initial
            }
            if (target.kind != TvLaunchHostKind.MAIN) {
                logGate("launch", "target_not_main")
                return rejected(request, HandoffReason.not_ready)
            }

            currentCoroutineContext().ensureActive()
            val created = generatorFactory(request)
            generator = created
            val cacheResult = headerCacheWriter.write(request.header)
            currentCoroutineContext().ensureActive()
            if (!cacheResult.ready) {
                logGate("launch", "cache_not_ready")
                return rejected(request, HandoffReason.not_ready)
            }

            val rechecked = withContext(mainDispatcher) {
                hostPort.captureSnapshot(request.authenticatedPeerId)
            }
            if (rechecked == null) {
                logGate("launch", "recheck_snapshot_null")
                return rejected(request, HandoffReason.not_ready)
            }
            if (rechecked.kind != TvLaunchHostKind.MAIN ||
                rechecked.instance !== target.instance ||
                rechecked.authorization == null ||
                rechecked.authorization !== target.authorization
            ) {
                logGate("launch", "recheck_host_or_auth")
                return rejected(request, HandoffReason.not_ready)
            }
            val recheck = validateHost(rechecked, request)
            if (recheck is CheckFailure) {
                logGate("launch", "recheck_validation")
                return rejected(request, recheck.reason, recheck.detail)
            }

            var navigated = false
            withContext(NonCancellable + mainDispatcher) {
                // Short synchronous critical section: an ended op can never navigate.
                if (!request.operation.beginNavigation()) {
                    logGate("launch", "navigation_op_ended")
                    return@withContext
                }
                try {
                    navigated = hostPort.navigateToPlayer(
                        rechecked,
                        created,
                        request.session,
                    ) {
                        started.set(true)
                    }
                } finally {
                    request.operation.settle(navigated)
                }
            }
            if (!navigated) {
                started.set(false)
                logGate("launch", "navigate_false")
                return rejected(request, HandoffReason.not_ready)
            }
            started.set(true)
            logGate("launch", "ok")
            return TvLaunchResult.Started(request.handoffId, request.episode.id)
        } catch (cancel: CancellationException) {
            logGate("launch", "cancelled")
            throw cancel
        } catch (error: Exception) {
            TvLinkFailureLog.log("tv-launch", error)
            logGate("launch", "error")
            return rejected(request, HandoffReason.not_ready)
        } finally {
            if (!started.get()) {
                generator?.let { PlayerRemotePort.clearForcedInitialLink(it) }
            }
            launchInFlight.set(false)
        }
    }

    private fun validateHost(
        snapshot: TvLaunchHostSnapshot,
        request: TvLaunchRequest,
    ): LaunchCheck {
        if (snapshot.kind != TvLaunchHostKind.MAIN &&
            snapshot.kind != TvLaunchHostKind.SETTINGS
        ) {
            logGate("validate", "kind")
            return CheckFailure(HandoffReason.not_ready)
        }
        if (!request.session.isLive()) {
            logGate("validate", "session")
            return CheckFailure(HandoffReason.not_ready)
        }
        if (snapshot.profile?.locked == true) {
            logGate("validate", "profile_locked")
            return CheckFailure(HandoffReason.profile_locked)
        }
        if (snapshot.authorization == null) {
            logGate("validate", "auth")
            return CheckFailure(HandoffReason.not_ready)
        }
        val caller = snapshot.caller
        if (caller == null) {
            logGate("validate", "caller_missing")
            return CheckFailure(HandoffReason.not_ready)
        }
        if (!caller.hasPlayGrant) {
            logGate("validate", "caller_grant")
            return CheckFailure(HandoffReason.not_ready)
        }
        if (caller.peerId != request.authenticatedPeerId) {
            logGate("validate", "caller_peer")
            return CheckFailure(HandoffReason.not_ready)
        }
        val stored = try {
            bindingLookup(request.authenticatedPeerId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            TvLinkFailureLog.log("binding-lookup", error)
            logGate("validate", "binding_error")
            null
        }
        val gate = ProfileGate.evaluate(
            ref = request.profile,
            storedBinding = stored,
            activeProfile = snapshot.profile,
            authenticatedPeerId = request.authenticatedPeerId,
        )
        if (!gate.approved) {
            val code = when (gate.outcome) {
                ProfileGateOutcome.profile_locked -> "profile_locked"
                ProfileGateOutcome.profile_mismatch -> "profile_mismatch"
                ProfileGateOutcome.not_ready -> "not_ready"
                ProfileGateOutcome.APPROVED -> "profile_mismatch"
            }
            logGate("validate", code)
            return CheckFailure(
                gate.wireReason ?: HandoffReason.profile_mismatch,
                gate.reasonDetail,
            )
        }
        logGate("validate", "ok")
        return CheckOk
    }

    private fun logGate(step: String, reason: String) {
        TvLinkLog.log("tvlaunch step=$step reason=$reason")
    }

    private fun rejected(
        request: TvLaunchRequest,
        reason: HandoffReason,
        detail: String? = null,
    ): TvLaunchResult.Rejected = TvLaunchResult.Rejected(request.handoffId, reason, detail)

    private sealed interface LaunchCheck
    private object CheckOk : LaunchCheck
    private data class CheckFailure(
        val reason: HandoffReason,
        val detail: String? = null,
    ) : LaunchCheck
}
