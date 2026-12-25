package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

internal const val EPISODE_PREFETCH_BEFORE_END_MS = 90_000L
internal const val EPISODE_COUNTDOWN_MS = 10_000L
internal const val EPISODE_REARM_BACK_MS = 30_000L
internal const val EPISODE_STAGED_STALE_MS = 10L * 60L * 1000L
internal const val EPISODE_UNREACHABLE_TEXT = "Open CloudStream on your phone to keep watching"

internal data class EpisodeNeighborInfo(
    val isPhoneSent: Boolean = false,
    val currentKey: String? = null,
    val hasPrev: Boolean = false,
    val hasNext: Boolean = false,
    val previousTitle: String? = null,
    val nextTitle: String? = null,
    val sourceAttached: Boolean = false,
) {
    override fun toString(): String =
        "EpisodeNeighborInfo(phoneSent=$isPhoneSent, hasKey=${currentKey != null}, " +
            "hasPrev=$hasPrev, hasNext=$hasNext)"
}

internal data class EpisodeNavUi(
    val hasPrev: Boolean = false,
    val hasNext: Boolean = false,
    val nextTitle: String? = null,
    val countdownSeconds: Int? = null,
    val findingTitle: String? = null,
    val episodeNotice: String? = null,
    /** True while a next episode is already being resolved/staged, counting down or being found. */
    val expectingNext: Boolean = false,
) {
    override fun toString(): String =
        "EpisodeNavUi(hasPrev=$hasPrev, hasNext=$hasNext, hasNextTitle=${nextTitle != null}, " +
            "hasCountdown=${countdownSeconds != null}, hasFinding=${findingTitle != null}, " +
            "hasNotice=${episodeNotice != null}, expectingNext=$expectingNext)"
}

internal fun episodeNavTitle(season: Int?, episode: Int, name: String? = null): String? {
    if (episode > 0) {
        return if (season != null && season > 0) "S${season}:E${episode}" else "E$episode"
    }
    return name?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun episodeNavKey(id: Int, seasonIndex: Int?, season: Int?, episode: Int): String =
    "$id|${seasonIndex ?: "-"}|${season ?: "-"}|$episode"

internal object TvEpisodeNavGate {
    private data class Registration(val tracker: PlayerEpisodeTracker, val onTickNeeded: () -> Unit)
    private val trackers = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<GeneratorPlayer, Registration>(),
    )

    fun register(player: GeneratorPlayer, tracker: PlayerEpisodeTracker, onTickNeeded: () -> Unit = {}) {
        trackers[player] = Registration(tracker, onTickNeeded)
    }

    fun unregister(player: GeneratorPlayer) {
        trackers.remove(player)
    }

    /** True only for phone-sent playback; TV-native returns false so upstream autoplay stays intact. */
    fun interceptUpstreamNext(player: GeneratorPlayer, ended: Boolean): Boolean {
        val registration = trackers[player] ?: return false
        val intercepted = registration.tracker.onUpstreamNext(ended)
        if (intercepted) {
            try { registration.onTickNeeded() } catch (_: Throwable) {}
        }
        return intercepted
    }

    fun interceptUpstreamPrev(player: GeneratorPlayer): Boolean {
        val registration = trackers[player] ?: return false
        return registration.tracker.onUpstreamPrev()
    }
}

internal interface TvEpisodeNavTvHook {
    fun onEpisodeHandoffLaunched(session: com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport, handoff: Handoff)
    fun onEpisodePrefetchedHandoff(session: com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport, handoff: Handoff): Boolean
    fun onEpisodeContinueWatchingResult(
        session: com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport,
        result: ContinueWatchingResult,
    )
    fun onEpisodeProfileChanged(
        session: com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport,
        profile: com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot?,
    )
}

internal class PlayerEpisodeTracker(
    private val nowMs: () -> Long,
    private val autoplayEnabled: () -> Boolean,
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
    private val sendRequest: (ContinueWatchingRequest, (Boolean) -> Unit) -> Unit,
    private val sendCancel: (ContinueWatchingCancel) -> Unit = {},
    private val launchStaged: (Handoff, String?, (Boolean) -> Unit) -> Unit,
    private val nativePrevious: () -> Unit = {},
    private val nativeNext: () -> Unit = {},
) {
    private enum class RequestKind { NONE, PREFETCH, END_RETRY, MANUAL }

    private val lock = Any()
    private val _ui = MutableStateFlow(EpisodeNavUi())
    val ui: StateFlow<EpisodeNavUi> = _ui

    private var phoneSent = false
    private var senderPeerId: String? = null
    private var currentHandoff: Handoff? = null
    private var currentKey: String? = null
    private var currentSiblings: List<WireEpisode> = emptyList()
    private var native: EpisodeNeighborInfo = EpisodeNeighborInfo()
    private var hasPrev = false
    private var hasNext = false
    private var previousTitle: String? = null
    private var nextTitle: String? = null

    private var staged: Handoff? = null
    private var stagedReceivedAtMs = 0L
    private var stagedDirection: Int? = null
    private var pendingRequestId: String? = null
    private var pendingDirection: Int? = null
    private var pendingKind = RequestKind.NONE
    private var pendingManual = false
    private var launchOnReady = false
    private var endRetryUsed = false
    private var prefetchFailed = false
    private var endTriggered = false
    private var countdownDeadlineMs: Long? = null
    private var endPositionMs = 0L
    private var canceled = false
    private var notice: String? = null
    private var findingTitle: String? = null
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var landing = false
    private var launchingHandoff: Handoff? = null
    private var pendingLaunchedPhoneKey: String? = null
    private var suppressCloseUntilAttach = false
    private val closedRequestIds = LinkedHashSet<String>()

    private fun publishLocked() {
        val remaining = countdownDeadlineMs?.let { deadline ->
            val left = deadline - nowMs()
            if (left <= 0L) 0 else ((left + 999L) / 1000L).toInt().coerceIn(0, 10)
        }
        val countdown = if (endTriggered && !canceled) remaining else null
        val prefetching = !canceled && notice == null &&
            (staged != null || (pendingRequestId != null && pendingKind == RequestKind.PREFETCH))
        val next = EpisodeNavUi(
            hasPrev = hasPrev,
            hasNext = hasNext,
            nextTitle = nextTitle,
            countdownSeconds = countdown,
            findingTitle = findingTitle,
            episodeNotice = notice,
            expectingNext = prefetching || countdown != null || findingTitle != null,
        )
        if (_ui.value != next) _ui.value = next
    }

    private fun closeRequestLocked(sendCancelMessage: Boolean) {
        val id = pendingRequestId ?: return
        pendingRequestId = null
        pendingDirection = null
        pendingKind = RequestKind.NONE
        pendingManual = false
        closedRequestIds.add(id)
        while (closedRequestIds.size > MAX_CLOSED_REQUESTS) closedRequestIds.remove(closedRequestIds.first())
        if (sendCancelMessage) {
            try { sendCancel(ContinueWatchingCancel(id)) } catch (_: Throwable) {}
        }
    }

    private fun resetPhoneStateLocked() {
        closeRequestLocked(sendCancelMessage = true)
        staged = null
        stagedReceivedAtMs = 0L
        stagedDirection = null
        launchOnReady = false
        endRetryUsed = false
        prefetchFailed = false
        endTriggered = false
        countdownDeadlineMs = null
        endPositionMs = 0L
        canceled = false
        notice = null
        findingTitle = null
        landing = false
        launchingHandoff = null
        lastPositionMs = 0L
        lastDurationMs = 0L
    }

    private fun siblingNext(handoff: Handoff): WireEpisode? {
        val current = handoff.episode
        return handoff.siblings.orEmpty()
            .filter { it.index > current.index }
            .minByOrNull { it.index }
    }

    private fun siblingPrev(handoff: Handoff): WireEpisode? {
        val current = handoff.episode
        return handoff.siblings.orEmpty()
            .filter { it.index < current.index }
            .maxByOrNull { it.index }
    }

    private fun episodeKey(handoff: Handoff): String =
        episodeNavKey(handoff.episode.id, handoff.episode.seasonIndex, handoff.episode.season, handoff.episode.episode)

    private fun applyHandoffMetadataLocked(handoff: Handoff) {
        val next = siblingNext(handoff)
        val prev = siblingPrev(handoff)
        hasNext = next != null
        hasPrev = prev != null
        nextTitle = next?.let { episodeNavTitle(it.season, it.episode, it.name) }
        previousTitle = prev?.let { episodeNavTitle(it.season, it.episode, it.name) }
    }

    fun onHandoffLaunched(sessionPeerId: String, handoff: Handoff) {
        synchronized(lock) {
            val key = episodeKey(handoff)
            if (phoneSent && currentHandoff?.id == handoff.id) {
                // Duplicate notification for the exact same handoff id; keep current state.
                return
            }
            phoneSent = true
            senderPeerId = sessionPeerId
            resetPhoneStateLocked()
            currentHandoff = handoff
            currentKey = key
            currentSiblings = handoff.siblings.orEmpty()
            pendingLaunchedPhoneKey = key
            suppressCloseUntilAttach = true
            applyHandoffMetadataLocked(handoff)
            publishLocked()
        }
    }

    private fun isExpectedNeighborLocked(handoff: Handoff, direction: Int): Boolean {
        val current = currentHandoff ?: return false
        if (handoff.header.id != current.header.id) return false
        if (handoff.header.apiName != current.header.apiName) return false
        if (handoff.episode.parentId != current.episode.parentId) return false
        if (handoff.episode.id == current.episode.id) return false
        val expected = if (direction > 0) siblingNext(current) else siblingPrev(current)
        if (expected != null && handoff.episode.id != expected.id) return false
        return true
    }

    fun onHandoffReceipt(sessionPeerId: String, handoff: Handoff): Boolean {
        synchronized(lock) {
            val id = handoff.correlationId ?: return false
            if (id in closedRequestIds) return true // late response after cancel/reset: consume
            if (id != pendingRequestId) return false
            if (!phoneSent || senderPeerId != sessionPeerId) return false
            val direction = pendingDirection ?: 1
            if (!isExpectedNeighborLocked(handoff, direction)) {
                val badId = pendingRequestId
                if (badId != null) {
                    onContinueWatchingResult(
                        sessionPeerId,
                        ContinueWatchingResult(badId, ContinueWatchingResultCode.resolve_failed),
                    )
                }
                return true
            }
            val now = nowMs()
            val kind = pendingKind
            val manual = pendingManual || launchOnReady
            pendingRequestId = null
            pendingDirection = null
            pendingKind = RequestKind.NONE
            pendingManual = false
            findingTitle = null
            notice = null
            prefetchFailed = false
            staged = handoff
            stagedReceivedAtMs = now
            stagedDirection = direction
            if (manual) {
                if (endTriggered || kind == RequestKind.MANUAL || launchOnReady) {
                    launchOnReady = false
                    launchStagedLocked(handoff)
                    return true
                }
            }
            // If countdown already reached zero while waiting, launch now.
            val deadline = countdownDeadlineMs
            if (endTriggered && deadline != null && now >= deadline && !canceled) {
                launchStagedLocked(handoff)
                return true
            }
            publishLocked()
            return true
        }
    }

    fun onContinueWatchingResult(sessionPeerId: String, result: ContinueWatchingResult) {
        synchronized(lock) {
            if (result.requestId != pendingRequestId || senderPeerId != sessionPeerId) return
            val kind = pendingKind
            val manual = pendingManual
            pendingRequestId = null
            pendingDirection = null
            pendingKind = RequestKind.NONE
            pendingManual = false
            closedRequestIds.add(result.requestId)
            when (kind) {
                RequestKind.PREFETCH -> {
                    prefetchFailed = true
                    if (endTriggered && !canceled && !endRetryUsed && staged == null) {
                        endRetryUsed = true
                        if (!startRequestLocked(direction = 1, kind = RequestKind.END_RETRY, manual = false)) {
                            failAfterRetryLocked()
                        }
                    }
                    publishLocked()
                }
                RequestKind.END_RETRY -> {
                    findingTitle = null
                    if (staged != null) {
                        // Stale fallback already received; keep it and launch at countdown end.
                        publishLocked()
                    } else {
                        failAfterRetryLocked()
                    }
                }
                RequestKind.MANUAL -> {
                    findingTitle = null
                    notice = EPISODE_UNREACHABLE_TEXT
                    launchOnReady = false
                    publishLocked()
                }
                RequestKind.NONE -> Unit
            }
        }
    }

    private fun failAfterRetryLocked() {
        if (endPositionMs <= 0L) endPositionMs = lastPositionMs
        countdownDeadlineMs = null
        findingTitle = null
        notice = EPISODE_UNREACHABLE_TEXT
        launchOnReady = false
        publishLocked()
    }

    private fun maybeRearmAfterSeekBackLocked() {
        val terminalEnd = canceled || (endTriggered && countdownDeadlineMs == null)
        if (!terminalEnd || endPositionMs <= 0L) return
        if (lastPositionMs >= endPositionMs - EPISODE_REARM_BACK_MS) return
        closeRequestLocked(sendCancelMessage = true)
        canceled = false
        endTriggered = false
        countdownDeadlineMs = null
        endPositionMs = 0L
        endRetryUsed = false
        prefetchFailed = false
        staged = null
        stagedReceivedAtMs = 0L
        stagedDirection = null
        launchOnReady = false
        findingTitle = null
        notice = null
    }

    private fun startRequestLocked(direction: Int, kind: RequestKind, manual: Boolean): Boolean {
        val handoff = currentHandoff ?: return false
        val id = newRequestId()
        val neighbor = if (direction > 0) siblingNext(handoff) else siblingPrev(handoff)
        val request = ContinueWatchingRequest(
            requestId = id,
            apiName = handoff.header.apiName,
            url = handoff.header.url,
            name = handoff.header.name,
            type = handoff.header.type,
            parentId = handoff.header.id,
            episodeId = handoff.episode.id,
            episode = handoff.episode.episode,
            season = handoff.episode.season,
            positionMs = lastPositionMs,
            durationMs = lastDurationMs,
            direction = direction,
            neighborEpisodeId = neighbor?.id,
        )
        pendingRequestId = id
        pendingDirection = direction
        pendingKind = kind
        pendingManual = manual
        notice = null
        try {
            sendRequest(request) { ok -> onRequestSendResult(id, ok) }
        } catch (_: Throwable) {
            onRequestSendResult(id, false)
        }
        return true
    }

    /** True while [requestId] is still the active send; used by the worker lane before sending. */
    fun isRequestPending(requestId: String): Boolean = synchronized(lock) {
        pendingRequestId == requestId && requestId !in closedRequestIds
    }

    /** Async worker send result; stale/cancelled results are dropped. Never holds a send lock. */
    fun onRequestSendResult(requestId: String, ok: Boolean) {
        synchronized(lock) {
            if (requestId in closedRequestIds) return
            if (pendingRequestId != requestId) return
            if (ok) return
            val kind = pendingKind
            pendingRequestId = null
            pendingDirection = null
            pendingKind = RequestKind.NONE
            pendingManual = false
            closedRequestIds.add(requestId)
            while (closedRequestIds.size > MAX_CLOSED_REQUESTS) closedRequestIds.remove(closedRequestIds.first())
            when (kind) {
                RequestKind.PREFETCH -> {
                    prefetchFailed = true
                    publishLocked()
                }
                RequestKind.END_RETRY -> {
                    findingTitle = null
                    failAfterRetryLocked()
                }
                RequestKind.MANUAL -> {
                    findingTitle = null
                    notice = EPISODE_UNREACHABLE_TEXT
                    launchOnReady = false
                    publishLocked()
                }
                RequestKind.NONE -> Unit
            }
        }
    }

    private fun launchStagedLocked(handoff: Handoff) {
        if (landing) return
        landing = true
        launchingHandoff = handoff
        countdownDeadlineMs = null
        notice = null
        findingTitle = null
        launchOnReady = false
        closeRequestLocked(sendCancelMessage = true)
        val peer = senderPeerId
        publishLocked()
        try {
            launchStaged(handoff, peer) { ok -> onStagedLaunchResult(handoff, ok) }
        } catch (_: Throwable) {
            onStagedLaunchResult(handoff, false)
        }
    }

    private fun completeLaunchLocked(handoff: Handoff) {
        if (launchingHandoff !== handoff) return
        launchingHandoff = null
        landing = false
        staged = null
        stagedDirection = null
        stagedReceivedAtMs = 0L
        countdownDeadlineMs = null
        endPositionMs = 0L
        endTriggered = false
        canceled = false
        notice = null
        findingTitle = null
        launchOnReady = false
        prefetchFailed = false
        endRetryUsed = false
        closeRequestLocked(sendCancelMessage = true)
        currentHandoff = handoff
        currentKey = episodeKey(handoff)
        currentSiblings = handoff.siblings.orEmpty()
        pendingLaunchedPhoneKey = currentKey
        suppressCloseUntilAttach = true
        lastPositionMs = handoff.startPositionMs ?: 0L
        lastDurationMs = handoff.episode.duration
        applyHandoffMetadataLocked(handoff)
    }

    fun onStagedLaunchResult(handoff: Handoff, ok: Boolean) {
        synchronized(lock) {
            if (launchingHandoff !== handoff) return
            if (ok) {
                completeLaunchLocked(handoff)
            } else {
                launchingHandoff = null
                landing = false
                endTriggered = true
                if (endPositionMs <= 0L) endPositionMs = lastPositionMs
                countdownDeadlineMs = null
                findingTitle = null
                launchOnReady = false
                staged = handoff
                stagedReceivedAtMs = nowMs()
                stagedDirection = 1
                notice = EPISODE_UNREACHABLE_TEXT
            }
            publishLocked()
        }
    }

    fun senderPeerId(): String? = synchronized(lock) { senderPeerId }

    fun hasStagedHandoff(): Boolean = synchronized(lock) { staged != null }

    fun needsTick(): Boolean = synchronized(lock) {
        endTriggered && !canceled && countdownDeadlineMs != null
    }

    fun onProfileChanged() {
        synchronized(lock) {
            closeRequestLocked(sendCancelMessage = true)
            staged = null
            stagedReceivedAtMs = 0L
            stagedDirection = null
            countdownDeadlineMs = null
            endPositionMs = 0L
            endTriggered = false
            canceled = false
            notice = null
            findingTitle = null
            launchOnReady = false
            prefetchFailed = false
            endRetryUsed = false
            landing = false
            launchingHandoff = null
            pendingLaunchedPhoneKey = null
            suppressCloseUntilAttach = false
            publishLocked()
        }
    }

    fun onPlayerInfo(info: EpisodeNeighborInfo, positionMs: Long, durationMs: Long, playing: Boolean, endedSignal: Boolean = false) {
        synchronized(lock) {
            onPlayerInfoLocked(info, positionMs, durationMs, playing, endedSignal)
        }
    }

    private fun onPlayerInfoLocked(info: EpisodeNeighborInfo, positionMs: Long, durationMs: Long, playing: Boolean, endedSignal: Boolean = false) {
            val launching = launchingHandoff
            if (launching != null && info.isPhoneSent && info.currentKey == episodeKey(launching)) {
                completeLaunchLocked(launching)
            }
            if (!info.isPhoneSent) {
                if (info.sourceAttached || info.hasPrev || info.hasNext) suppressCloseUntilAttach = false
                if (phoneSent && pendingLaunchedPhoneKey != null && !info.sourceAttached) {
                    // Ignore the previous stale player while navigation to the new phone-sent player settles.
                    publishLocked()
                    return
                }
                if (phoneSent) {
                    resetPhoneStateLocked()
                    staged = null
                    currentHandoff = null
                    currentKey = null
                    currentSiblings = emptyList()
                    phoneSent = false
                    senderPeerId = null
                    pendingLaunchedPhoneKey = null
                }
                native = info
                val next = info.nextTitle
                val prev = info.previousTitle
                if (currentKey != info.currentKey) {
                    currentKey = info.currentKey
                    // Different TV-native title/episode started: drop any stale phone state.
                    resetPhoneStateLocked()
                    staged = null
                }
                hasPrev = info.hasPrev
                hasNext = info.hasNext
                nextTitle = next
                previousTitle = prev
                lastPositionMs = positionMs
                lastDurationMs = durationMs
                publishLocked()
                return
            }
            // Phone-sent playback. A newer source/title key resets old staged state.
            val infoKey = info.currentKey
            if (pendingLaunchedPhoneKey != null && infoKey != null &&
                infoKey != pendingLaunchedPhoneKey
            ) {
                // The previous player can still sample while the newly launched handoff attaches.
                publishLocked()
                return
            }
            if (currentHandoff != null && infoKey != null && infoKey != currentKey) {
                // New player for a different episode (likely staged launch or reload); reset.
                resetPhoneStateLocked()
                staged = null
            }
            phoneSent = true
            if (info.sourceAttached || info.hasPrev || info.hasNext) suppressCloseUntilAttach = false
            if (infoKey != null && infoKey == pendingLaunchedPhoneKey) pendingLaunchedPhoneKey = null
            lastPositionMs = positionMs.coerceAtLeast(0L)
            lastDurationMs = durationMs
            val now = nowMs()
            maybeRearmAfterSeekBackLocked()
            if (endedSignal) {
                if (!endTriggered && !canceled && autoplayEnabled() && hasNext) {
                    endTriggered = true
                    endRetryUsed = false
                    countdownDeadlineMs = now + EPISODE_COUNTDOWN_MS
                    endPositionMs = lastPositionMs
                    findingTitle = null
                    notice = null
                    if (staged == null) {
                        if (pendingRequestId != null && pendingKind == RequestKind.PREFETCH) {
                            // A slow 90s ask is replaced by the single end retry during the countdown.
                            closeRequestLocked(sendCancelMessage = true)
                        }
                        if (pendingRequestId == null && !endRetryUsed) {
                            endRetryUsed = true
                            if (!startRequestLocked(direction = 1, kind = RequestKind.END_RETRY, manual = false)) {
                                failAfterRetryLocked()
                                return
                            }
                        }
                    } else if (now - stagedReceivedAtMs > EPISODE_STAGED_STALE_MS &&
                        !endRetryUsed && pendingRequestId == null
                    ) {
                        endRetryUsed = true
                        // Keep the old staged handoff as fallback if the refresh fails.
                        startRequestLocked(direction = 1, kind = RequestKind.END_RETRY, manual = false)
                    }
                }
                publishLocked()
                return
            }
            if (endTriggered && !canceled && countdownDeadlineMs != null &&
                lastPositionMs < endPositionMs - 2_000L
            ) {
                // Seeking back during the countdown cancels it but keeps the prefetched episode.
                endTriggered = false
                countdownDeadlineMs = null
                endPositionMs = 0L
                findingTitle = null
                notice = null
            }
            if (lastDurationMs > 0L) {
                val remaining = lastDurationMs - lastPositionMs
                if (!endTriggered && !canceled && autoplayEnabled() && hasNext) {
                    val shouldPrefetch = remaining in 1..EPISODE_PREFETCH_BEFORE_END_MS
                    if (shouldPrefetch && staged == null && pendingRequestId == null && !prefetchFailed) {
                        if (!startRequestLocked(direction = 1, kind = RequestKind.PREFETCH, manual = false)) {
                            prefetchFailed = true
                        }
                    }
                }
            }
            if (endTriggered && !canceled) {
                val deadline = countdownDeadlineMs
                if (deadline != null) {
                    val left = deadline - now
                    if (left <= 0L) {
                        val ready = staged
                        if (ready != null) {
                            launchStagedLocked(ready)
                            return
                        }
                        if (pendingRequestId != null) {
                            closeRequestLocked(sendCancelMessage = true)
                        }
                        failAfterRetryLocked()
                        return
                    }
                }
            }
            publishLocked()
        }

    /** Called from GeneratorPlayer.nextEpisode() only for registered phone-sent players. */
    fun onUpstreamNext(ended: Boolean): Boolean {
        synchronized(lock) {
            if (!phoneSent) return false
            if (ended) {
                onUpstreamEnded()
            } else {
                onCommand(PlayerEpisodeAction.next)
            }
            return true
        }
    }

    fun onUpstreamPrev(): Boolean {
        synchronized(lock) {
            if (!phoneSent) return false
            onCommand(PlayerEpisodeAction.previous)
            return true
        }
    }

    fun onUpstreamEnded(): Boolean {
        synchronized(lock) {
            if (!phoneSent) return false
            onPlayerInfoLocked(
                EpisodeNeighborInfo(isPhoneSent = true, currentKey = currentKey),
                lastPositionMs,
                lastDurationMs,
                playing = false,
                endedSignal = true,
            )
            return true
        }
    }

    fun onCommand(action: PlayerEpisodeAction) {
        synchronized(lock) {
            if (!phoneSent) {
                when (action) {
                    PlayerEpisodeAction.previous -> if (native.hasPrev) nativePrevious()
                    PlayerEpisodeAction.next -> if (native.hasNext) nativeNext()
                    else -> Unit
                }
                return
            }
            when (action) {
                PlayerEpisodeAction.previous -> requestManualLocked(direction = -1)
                PlayerEpisodeAction.next -> requestManualLocked(direction = 1)
                PlayerEpisodeAction.playNow -> playNowLocked()
                PlayerEpisodeAction.cancel -> cancelLocked()
            }
        }
    }

    private fun requestManualLocked(direction: Int) {
        if (!autoplayEnabled()) {
            // Manual next/prev still works when autoplay is off.
        }
        if (canceled) canceled = false
        val desiredTitle = if (direction < 0) previousTitle else nextTitle
        if (staged != null && stagedDirection == direction) {
            val ready = staged!!
            launchStagedLocked(ready)
            return
        }
        if (pendingRequestId != null) return // double press = one request
        if (direction < 0 && !hasPrev) return
        if (direction > 0 && !hasNext) return
        findingTitle = desiredTitle?.let { "Finding $it..." }
            ?: if (direction < 0) "Finding previous episode..." else "Finding next episode..."
        launchOnReady = true
        notice = null
        if (!startRequestLocked(direction, RequestKind.MANUAL, manual = true)) {
            findingTitle = null
            launchOnReady = false
            notice = EPISODE_UNREACHABLE_TEXT
        }
        publishLocked()
    }

    private fun playNowLocked() {
        if (canceled) return
        val ready = staged
        if (ready != null) {
            launchStagedLocked(ready)
            return
        }
        if (!hasNext) return
        if (pendingRequestId != null) {
            launchOnReady = true
            return
        }
        launchOnReady = true
        findingTitle = nextTitle?.let { "Finding $it..." } ?: "Finding next episode..."
        if (!startRequestLocked(1, RequestKind.END_RETRY, manual = false)) {
            findingTitle = null
            launchOnReady = false
            notice = EPISODE_UNREACHABLE_TEXT
        }
        publishLocked()
    }

    private fun cancelLocked() {
        canceled = true
        endTriggered = true
        if (endPositionMs <= 0L) endPositionMs = lastPositionMs
        countdownDeadlineMs = null
        staged = null
        launchOnReady = false
        findingTitle = null
        notice = null
        closeRequestLocked(sendCancelMessage = true)
        publishLocked()
    }

    fun onPlayerClosed(force: Boolean = false) {
        synchronized(lock) {
            if (!force && (landing || launchingHandoff != null || pendingLaunchedPhoneKey != null ||
                    suppressCloseUntilAttach)
            ) {
                // Player fragment swap during an accepted/staged launch: the old player's close
                // must not wipe the handoff metadata already set for the new episode.
                closeRequestLocked(sendCancelMessage = true)
                publishLocked()
                return
            }
            closeRequestLocked(sendCancelMessage = true)
            phoneSent = false
            senderPeerId = null
            currentHandoff = null
            currentKey = null
            currentSiblings = emptyList()
            native = EpisodeNeighborInfo()
            hasPrev = false
            hasNext = false
            previousTitle = null
            nextTitle = null
            staged = null
            stagedReceivedAtMs = 0L
            stagedDirection = null
            endTriggered = false
            countdownDeadlineMs = null
            endPositionMs = 0L
            canceled = false
            notice = null
            findingTitle = null
            prefetchFailed = false
            endRetryUsed = false
            launchOnReady = false
            lastPositionMs = 0L
            lastDurationMs = 0L
            landing = false
            launchingHandoff = null
            pendingLaunchedPhoneKey = null
            suppressCloseUntilAttach = false
            publishLocked()
        }
    }

    private companion object {
        const val MAX_CLOSED_REQUESTS = 64
    }
}

/** Immediate previous/next metadata in provider order, same dub/sub, for the existing handoff. */
internal fun tvLinkEpisodeSiblings(
    currentEpisodes: Map<com.lagradost.cloudstream3.ui.result.ResultViewModel2.EpisodeIndexer, List<com.lagradost.cloudstream3.ui.result.ResultEpisode>>,
    currentIndex: com.lagradost.cloudstream3.ui.result.ResultViewModel2.EpisodeIndexer?,
    click: com.lagradost.cloudstream3.ui.result.ResultEpisode,
): List<com.lagradost.cloudstream3.ui.result.ResultEpisode> {
    val dub = currentIndex?.dubStatus
    val ordered = currentEpisodes.entries
        .filter { dub == null || it.key.dubStatus == dub }
        .flatMap { it.value }
        .distinctBy { it.id }
        .sortedWith { a, b -> TvLinkEpisodeOrder.compare(a, b) }
    val at = ordered.indexOfFirst { it.id == click.id }
    if (at < 0) return emptyList()
    val baseIndex = click.index
    return buildList {
        ordered.getOrNull(at - 1)?.let { add(it.copy(index = baseIndex - 1)) }
        ordered.getOrNull(at + 1)?.let { add(it.copy(index = baseIndex + 1)) }
    }
}
