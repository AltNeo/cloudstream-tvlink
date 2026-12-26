package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.player.LOADTYPE_ALL
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class CwResolvedPlayback(
    val links: List<ExtractorLink>,
    val subs: List<com.lagradost.cloudstream3.ui.player.SubtitleData>,
) {
    override fun toString(): String =
        "CwResolvedPlayback(linkCount=${links.size}, subCount=${subs.size})"
}

private data class CwAdjacentCandidate(val group: Int?, val episode: ResultEpisode)

/** Builds provider-ordered candidates, same dub/sub, across seasons. */
private fun continueWatchingCandidates(
    response: LoadResponse,
    request: ContinueWatchingRequest,
): List<CwAdjacentCandidate> {
    val mainId = try { response.getId() } catch (_: Throwable) { request.parentId }
    if (request.parentId != mainId) return emptyList()
    fun build(
        id: Int,
        episode: Int,
        seasonIndex: Int?,
        season: Int?,
        data: String,
        name: String?,
        poster: String?,
        index: Int,
        description: String? = null,
        airDate: Long? = null,
        runTime: Int? = null,
    ): ResultEpisode = ResultEpisode(
        headerName = response.name,
        name = name,
        poster = poster ?: response.posterUrl,
        episode = episode,
        seasonIndex = seasonIndex,
        season = season,
        data = data,
        apiName = response.apiName,
        id = id,
        index = index,
        position = request.positionMs,
        duration = request.durationMs,
        score = null,
        description = description,
        isFiller = null,
        tvType = response.type,
        parentId = request.parentId,
        videoWatchState = VideoWatchState.None,
        airDate = airDate,
        runTime = runTime,
    )

    fun normalizeName(name: String?): String? {
        if (name == null) return null
        val match = Regex("^[eE]pisode [0-9]*(.*)").find(name) ?: return name
        val suffix = match.groupValues[1]
        return if (suffix.isEmpty()) null else name
    }

    fun seasonDisplay(responseSeasons: List<com.lagradost.cloudstream3.SeasonData>?, raw: Int?): Int? {
        if (raw == null) return null
        val data = responseSeasons?.firstOrNull { it.season == raw }
        return data?.displaySeason ?: raw
    }

    val candidates = ArrayList<CwAdjacentCandidate>()
    when (response) {
        is TvSeriesLoadResponse -> {
            val existing = HashSet<Int>()
            for ((index, ep) in response.episodes.withIndex()) {
                val episodeIndex = ep.episode ?: (index + 1)
                val id = mainId + (ep.season?.times(100_000) ?: 0) + episodeIndex + 1
                if (!existing.add(id)) continue
                val seasonData = response.seasonNames?.firstOrNull { it.season == ep.season }
                candidates += CwAdjacentCandidate(
                    null,
                    build(
                        id = id,
                        episode = episodeIndex,
                        seasonIndex = ep.season,
                        season = seasonDisplay(response.seasonNames, ep.season),
                        data = ep.data,
                        name = normalizeName(ep.name),
                        poster = ep.posterUrl,
                        index = index,
                        description = ep.description,
                        airDate = ep.date,
                        runTime = ep.runTime,
                    ),
                )
            }
        }
        is AnimeLoadResponse -> {
            val existing = HashSet<Int>()
            for ((dub, list) in response.episodes) {
                val idIndex = dub.id
                for ((index, ep) in list.withIndex()) {
                    val episodeIndex = ep.episode ?: (index + 1)
                    val id = mainId + episodeIndex + idIndex * 1_000_000 +
                        (ep.season?.times(10_000) ?: 0)
                    if (!existing.add(id)) continue
                    candidates += CwAdjacentCandidate(
                        idIndex,
                        build(
                            id = id,
                            episode = episodeIndex,
                            seasonIndex = ep.season,
                            season = seasonDisplay(response.seasonNames, ep.season),
                            data = ep.data,
                            name = normalizeName(ep.name),
                            poster = ep.posterUrl,
                            index = index,
                            description = ep.description,
                            airDate = ep.date,
                            runTime = ep.runTime,
                        ),
                    )
                }
            }
        }
        is MovieLoadResponse -> {
            if (request.episode == 0 && request.season == null && request.parentId == mainId) {
                candidates += CwAdjacentCandidate(
                    null,
                    build(
                        id = mainId,
                        episode = 0,
                        seasonIndex = null,
                        season = null,
                        data = response.dataUrl,
                        name = response.name,
                        poster = response.posterUrl,
                        index = 0,
                        description = response.plot,
                    ),
                )
            }
        }
        is LiveStreamLoadResponse -> {
            if (request.episode == 0 && request.season == null && request.parentId == mainId) {
                candidates += CwAdjacentCandidate(
                    null,
                    build(
                        id = mainId,
                        episode = 0,
                        seasonIndex = null,
                        season = null,
                        data = response.dataUrl,
                        name = response.name,
                        poster = response.posterUrl,
                        index = 0,
                        description = response.plot,
                    ),
                )
            }
        }
        is TorrentLoadResponse -> {
            val data = response.torrent?.takeIf { it.isNotBlank() }
                ?: response.magnet?.takeIf { it.isNotBlank() }
            if (data != null && request.episode == 0 && request.season == null &&
                request.parentId == mainId
            ) {
                candidates += CwAdjacentCandidate(
                    null,
                    build(
                        id = mainId,
                        episode = 0,
                        seasonIndex = null,
                        season = null,
                        data = data,
                        name = response.name,
                        poster = response.posterUrl,
                        index = 0,
                        description = response.plot,
                    ),
                )
            }
        }
        else -> return emptyList()
    }
    return candidates
}

private fun matchesContinueWatchingRequest(ep: ResultEpisode, request: ContinueWatchingRequest): Boolean =
    ep.id == request.episodeId && ep.episode == request.episode && ep.season == request.season

/** Exact episode selection for a phone-resolved card; never falls back to episode 1. */
internal fun selectExactContinueWatchingEpisode(
    response: LoadResponse,
    rawRequest: ContinueWatchingRequest,
): ResultEpisode? {
    val request = rawRequest.normalized()
    val exact = continueWatchingCandidates(response, request)
        .map { it.episode }
        .filter { matchesContinueWatchingRequest(it, request) }
    return if (exact.size == 1) exact.single() else null
}

internal data class AdjacentContinueWatchingSelection(
    val episode: ResultEpisode,
    val siblings: List<ResultEpisode>,
)

/** Next/previous exact episode in provider order across seasons, same dub/sub. */
internal fun selectAdjacentContinueWatchingEpisode(
    response: LoadResponse,
    rawRequest: ContinueWatchingRequest,
    direction: Int,
): AdjacentContinueWatchingSelection? {
    val request = rawRequest.normalized()
    val candidates = continueWatchingCandidates(response, request)
    val currentIndex = candidates.indexOfFirst { matchesContinueWatchingRequest(it.episode, request) }
    if (currentIndex < 0) return null
    val group = candidates[currentIndex].group
    val sameGroup = candidates
        .filter { it.group == group }
        .sortedWith { a, b -> TvLinkEpisodeOrder.compare(a.episode, b.episode) }
    val position = sameGroup.indexOfFirst { matchesContinueWatchingRequest(it.episode, request) }
    if (position < 0) return null
    val exactNeighbor = request.neighborEpisodeId
    val targetPosition = if (exactNeighbor != null) {
        sameGroup.indexOfFirst { it.episode.id == exactNeighbor }
    } else {
        position + direction
    }
    if (targetPosition < 0 || targetPosition >= sameGroup.size) return null
    val target = sameGroup[targetPosition].episode
    if (target.id == request.episodeId) return null
    val siblings = buildList {
        sameGroup.getOrNull(targetPosition - 1)?.episode?.let {
            add(it.copy(index = 0, position = 0L, duration = 0L))
        }
        sameGroup.getOrNull(targetPosition + 1)?.episode?.let {
            add(it.copy(index = 2, position = 0L, duration = 0L))
        }
    }
    return AdjacentContinueWatchingSelection(
        episode = target.copy(index = 1, position = 0L, duration = 0L),
        siblings = siblings,
    )
}

/** Prev/next of an exactly started episode (same group and order as the adjacent path), so the TV gets Next. */
internal fun selectExactContinueWatchingSiblings(
    response: LoadResponse,
    rawRequest: ContinueWatchingRequest,
): List<ResultEpisode> {
    val request = rawRequest.normalized()
    val candidates = continueWatchingCandidates(response, request)
    val current = candidates.firstOrNull { matchesContinueWatchingRequest(it.episode, request) } ?: return emptyList()
    val sameGroup = candidates
        .filter { it.group == current.group }
        .sortedWith { a, b -> TvLinkEpisodeOrder.compare(a.episode, b.episode) }
    val at = sameGroup.indexOfFirst { matchesContinueWatchingRequest(it.episode, request) }
    if (at < 0) return emptyList()
    return buildList {
        sameGroup.getOrNull(at - 1)?.episode?.let { add(it.copy(index = 0, position = 0L, duration = 0L)) }
        sameGroup.getOrNull(at + 1)?.episode?.let { add(it.copy(index = 2, position = 0L, duration = 0L)) }
    }
}

/** Production phone-side provider/link resolver; no phone UI and no header cache disk writes. */
internal object ContinueWatchingPhoneBackend {
    fun hasExtension(apiName: String): Boolean = APIHolder.getApiFromNameNull(apiName) != null

    suspend fun loadResponse(apiName: String, url: String): LoadResponse? {
        val api = APIHolder.getApiFromNameNull(apiName) ?: return null
        return (APIRepository(api).load(url) as? Resource.Success)?.value
    }

    suspend fun resolvePlayback(
        response: LoadResponse,
        episode: ResultEpisode,
    ): CwResolvedPlayback? {
        val links = java.util.Collections.synchronizedSet(LinkedHashSet<ExtractorLink>())
        val subs = java.util.Collections.synchronizedSet(
            LinkedHashSet<com.lagradost.cloudstream3.ui.player.SubtitleData>(),
        )
        val generator = RepoLinkGenerator(listOf(episode), response)
        val ok = generator.generateLinks(
            clearCache = false,
            sourceTypes = LOADTYPE_ALL,
            callback = { (link, _) -> if (link != null) links.add(link) },
            subtitleCallback = { sub -> subs.add(sub) },
            offset = 0,
            isCasting = false,
        )
        if (!ok || links.isEmpty()) return null
        val linked = synchronized(links) { links.toList() }
        val subtitles = synchronized(subs) { subs.toList() }
        return CwResolvedPlayback(linked, subtitles)
    }
}

/**
 * Phone-side resolver for TV Continue Watching requests. Reuses the existing handoff send path;
 * cancellation/replace only suppresses phone work, while TV correlation fences remain authoritative.
 */
internal class ContinueWatchingPhoneResolver(
    private val sendResult: suspend (TvLinkPhoneTarget, ContinueWatchingResult) -> Boolean,
    private val sendHandoff: suspend (String, SendToTvRequest) -> Unit,
    private val currentTarget: () -> TvLinkPhoneTarget?,
    private val profileFor: (TvLinkPhoneTarget) -> ProfileSnapshot?,
    private val hasExtension: (String) -> Boolean = ContinueWatchingPhoneBackend::hasExtension,
    private val loadResponse: suspend (String, String) -> LoadResponse? = ContinueWatchingPhoneBackend::loadResponse,
    private val resolvePlayback: suspend (LoadResponse, ResultEpisode) -> CwResolvedPlayback? =
        ContinueWatchingPhoneBackend::resolvePlayback,
    private val prefetchHandoff: (suspend (TvLinkPhoneTarget, ContinueWatchingRequest, SendToTvRequest) -> Boolean)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private val closedRequests = LinkedHashSet<String>()
    private val activeByPeer = HashMap<String, String>()
    private val jobs = HashMap<String, Job>()

    fun nextRequestId(): String = newRequestId()

    fun onRequest(scope: CoroutineScope, target: TvLinkPhoneTarget, request: ContinueWatchingRequest) {
        synchronized(lock) {
            if (!sameTarget(target, currentTarget())) return
            if (request.requestId in closedRequests) return
            activeByPeer[target.peerId]?.takeIf { it != request.requestId }?.let { previous ->
                closeLocked(previous)
                jobs.remove(previous)?.cancel()
            }
            activeByPeer[target.peerId] = request.requestId
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            handle(target, request)
        }
        val startNow = synchronized(lock) {
            if (request.requestId in closedRequests) {
                false
            } else {
                jobs[request.requestId] = job
                true
            }
        }
        if (startNow) job.start() else job.cancel()
    }

    fun onCancel(target: TvLinkPhoneTarget, cancel: ContinueWatchingCancel) {
        synchronized(lock) {
            if (!sameTarget(target, currentTarget())) return
            closeLocked(cancel.requestId)
            jobs.remove(cancel.requestId)?.cancel()
            if (activeByPeer[target.peerId] == cancel.requestId) activeByPeer.remove(target.peerId)
        }
    }

    private suspend fun handle(target: TvLinkPhoneTarget, rawRequest: ContinueWatchingRequest) {
        val request = rawRequest.normalized()
        try {
            if (isClosed(request.requestId)) return
            if (!hasExtension(request.apiName)) {
                sendFailure(target, request, ContinueWatchingResultCode.missing_extension)
                return
            }
            val capturedProfile = profileFor(target)
            if (capturedProfile == null) {
                sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
                return
            }
            val response = try {
                loadResponse(request.apiName, request.url)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-phone-load", error)
                null
            }
            if (isClosed(request.requestId)) return
            if (response == null) {
                sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
                return
            }
            val direction = request.direction
            val adjacent = if (direction == null) null else selectAdjacentContinueWatchingEpisode(response, request, direction)
            val episode = if (direction == null) {
                selectExactContinueWatchingEpisode(response, request)
            } else {
                adjacent?.episode
            }
            if (episode == null) {
                sendFailure(target, request, ContinueWatchingResultCode.episode_not_found)
                return
            }
            val resolved = try {
                resolvePlayback(response, episode)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-phone-resolve", error)
                null
            }
            if (isClosed(request.requestId)) return
            if (resolved == null) {
                sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
                return
            }
            if (!sameTarget(target, currentTarget())) return
            if (profileFor(target) != capturedProfile) {
                sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
                return
            }
            if (isClosed(request.requestId)) return
            val header = DownloadObjects.DownloadHeaderCached(
                apiName = response.apiName,
                url = response.url,
                type = response.type,
                name = response.name,
                poster = response.posterUrl,
                cacheTime = clockMs(),
                id = request.parentId,
            )
            val handoffRequest = SendToTvRequest(
                episode = episode,
                links = resolved.links,
                subtitles = resolved.subs,
                correlationId = request.requestId,
                headerOverride = header,
                siblings = adjacent?.siblings ?: selectExactContinueWatchingSiblings(response, request),
            )
            try {
                if (direction != null && prefetchHandoff != null) {
                    if (!prefetchHandoff.invoke(target, request, handoffRequest)) {
                        sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
                    }
                } else {
                    sendHandoff(target.peerId, handoffRequest)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-phone-send", error)
                sendFailure(target, request, ContinueWatchingResultCode.resolve_failed)
            }
        } finally {
            synchronized(lock) {
                closeLocked(request.requestId)
                jobs.remove(request.requestId)
                if (activeByPeer[target.peerId] == request.requestId) activeByPeer.remove(target.peerId)
            }
        }
    }

    private suspend fun sendFailure(
        target: TvLinkPhoneTarget,
        request: ContinueWatchingRequest,
        code: ContinueWatchingResultCode,
    ) {
        val allowed = synchronized(lock) {
            if (request.requestId in closedRequests) {
                false
            } else {
                closeLocked(request.requestId)
                if (activeByPeer[target.peerId] == request.requestId) activeByPeer.remove(target.peerId)
                true
            }
        }
        if (!allowed) return
        try {
            sendResult(target, ContinueWatchingResult(request.requestId, code))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            TvLinkFailureLog.log("cw-phone-result", error)
        }
        TvLinkLog.log("cw-phone result=${code.name}")
    }

    private fun isClosed(requestId: String): Boolean = synchronized(lock) {
        requestId in closedRequests
    }

    private fun closeLocked(requestId: String) {
        closedRequests.add(requestId)
        while (closedRequests.size > MAX_CLOSED) {
            val oldest = closedRequests.firstOrNull() ?: break
            closedRequests.remove(oldest)
        }
    }

    private fun sameTarget(a: TvLinkPhoneTarget, b: TvLinkPhoneTarget?): Boolean =
        b != null && a.peerId == b.peerId && a.sessionToken == b.sessionToken &&
            a.sessionGeneration == b.sessionGeneration

    private companion object {
        const val MAX_CLOSED = 64
    }
}
