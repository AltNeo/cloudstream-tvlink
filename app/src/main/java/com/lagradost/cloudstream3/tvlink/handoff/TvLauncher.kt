package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    suspend fun launch(request: TvLaunchRequest): TvLaunchResult {
        if (!launchInFlight.compareAndSet(false, true)) {
            return rejected(request, HandoffReason.busy)
        }
        var generator: RemoteLinkGenerator? = null
        val started = AtomicBoolean(false)
        try {
            if (request.links.isEmpty()) {
                return rejected(request, HandoffReason.unsupported)
            }
            val initial = withContext(mainDispatcher) {
                hostPort.captureSnapshot(request.authenticatedPeerId)
            } ?: return rejected(request, HandoffReason.not_ready)
            val initialCheck = validateHost(initial, request)
            if (initialCheck is CheckFailure) {
                return rejected(request, initialCheck.reason, initialCheck.detail)
            }

            val target = if (initial.kind == TvLaunchHostKind.SETTINGS) {
                val transitioned = withContext(mainDispatcher) {
                    hostPort.transitionSettingsToMain(initial, request.authenticatedPeerId)
                } ?: return rejected(request, HandoffReason.not_ready)
                if (transitioned.kind != TvLaunchHostKind.MAIN ||
                    transitioned.instance === initial.instance
                ) {
                    return rejected(request, HandoffReason.not_ready)
                }
                val transitionCheck = validateHost(transitioned, request)
                if (transitionCheck is CheckFailure) {
                    return rejected(request, transitionCheck.reason, transitionCheck.detail)
                }
                transitioned
            } else {
                initial
            }
            if (target.kind != TvLaunchHostKind.MAIN) {
                return rejected(request, HandoffReason.not_ready)
            }

            val created = generatorFactory(request)
            generator = created
            val cacheResult = headerCacheWriter.write(request.header)
            if (!cacheResult.ready) {
                return rejected(request, HandoffReason.not_ready)
            }

            val rechecked = withContext(mainDispatcher) {
                hostPort.captureSnapshot(request.authenticatedPeerId)
            } ?: return rejected(request, HandoffReason.not_ready)
            if (rechecked.kind != TvLaunchHostKind.MAIN ||
                rechecked.instance !== target.instance ||
                rechecked.authorization == null ||
                rechecked.authorization !== target.authorization
            ) {
                return rejected(request, HandoffReason.not_ready)
            }
            val recheck = validateHost(rechecked, request)
            if (recheck is CheckFailure) {
                return rejected(request, recheck.reason, recheck.detail)
            }

            var navigated = false
            withContext(mainDispatcher) {
                navigated = hostPort.navigateToPlayer(
                    rechecked,
                    created,
                    request.session,
                ) {
                    started.set(true)
                }
            }
            if (!navigated) {
                return rejected(request, HandoffReason.not_ready)
            }
            started.set(true)
            return TvLaunchResult.Started(request.handoffId, request.episode.id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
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
            return CheckFailure(HandoffReason.not_ready)
        }
        if (!request.session.isLive()) {
            return CheckFailure(HandoffReason.not_ready)
        }
        if (snapshot.profile?.locked == true) {
            return CheckFailure(HandoffReason.profile_locked)
        }
        if (snapshot.authorization == null) {
            return CheckFailure(HandoffReason.not_ready)
        }
        val caller = snapshot.caller
        if (caller == null ||
            !caller.hasPlayGrant ||
            caller.peerId != request.authenticatedPeerId
        ) {
            return CheckFailure(HandoffReason.not_ready)
        }
        val stored = try {
            bindingLookup(request.authenticatedPeerId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        val gate = ProfileGate.evaluate(
            ref = request.profile,
            storedBinding = stored,
            activeProfile = snapshot.profile,
            authenticatedPeerId = request.authenticatedPeerId,
        )
        if (!gate.approved) {
            return CheckFailure(
                gate.wireReason ?: HandoffReason.profile_mismatch,
                gate.reasonDetail,
            )
        }
        return CheckOk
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
