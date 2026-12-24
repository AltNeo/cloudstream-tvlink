package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot

internal data class CwLivePhone(
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
    val name: String,
    val connectionOrder: Long,
    val playGranted: Boolean,
) {
    override fun toString(): String =
        "CwLivePhone(peerPresent=${peerId.isNotBlank()}, sessionGeneration=$sessionGeneration, " +
            "connectionOrder=$connectionOrder, playGranted=$playGranted)"
}

internal data class CwPending(
    val requestId: String,
    val parentId: Int,
    val episodeId: Int,
    val episode: Int,
    val season: Int?,
    val phone: CwLivePhone,
    val profile: ProfileSnapshot?,
    val issuedAtMs: Long,
    val deadlineMs: Long,
    val boundHandoffId: String? = null,
) {
    override fun toString(): String =
        "CwPending(requestIdPresent=${requestId.isNotBlank()}, " +
            "peerPresent=${phone.peerId.isNotBlank()}, bound=${boundHandoffId != null})"
}

internal data class CwStart(val pending: CwPending, val replaced: CwPending?)

internal data class CwPhoneResult(val pending: CwPending, val code: ContinueWatchingResultCode)

/**
 * Pure TV-side Continue Watching registry: one pending request, deterministic phone selection,
 * exact session/profile correlation checks and one-shot navigation claim. No Android, disk, I/O
 * or callbacks run under this lock.
 */
internal class ContinueWatchingCore(
    private val timeoutMs: Long = 60_000L,
) {
    private val lock = Any()
    private var pending: CwPending? = null
    private val closedRequestIds = LinkedHashSet<String>()
    private val senderByParent = LinkedHashMap<Int, String>()

    fun selectPhone(parentId: Int, livePhones: List<CwLivePhone>): CwLivePhone? = synchronized(lock) {
        val eligible = livePhones.filter {
            it.playGranted && it.peerId.isNotBlank() && it.sessionToken.isNotBlank() &&
                it.sessionGeneration >= 1L
        }
        if (eligible.isEmpty()) return null
        val preferredPeer = senderByParent[parentId]
        if (preferredPeer != null) {
            eligible.filter { it.peerId == preferredPeer }.maxWithOrNull(LIVE_ORDER)?.let { return it }
        }
        eligible.maxWithOrNull(LIVE_ORDER)
    }

    fun begin(
        request: ContinueWatchingRequest,
        phone: CwLivePhone,
        profile: ProfileSnapshot?,
        nowMs: Long,
    ): CwStart = synchronized(lock) {
        val previous = pending
        previous?.let { closeLocked(it.requestId) }
        val next = CwPending(
            requestId = request.requestId,
            parentId = request.parentId,
            episodeId = request.episodeId,
            episode = request.episode,
            season = request.season,
            phone = phone,
            profile = profile,
            issuedAtMs = nowMs,
            deadlineMs = nowMs + timeoutMs,
        )
        pending = next
        CwStart(next, previous)
    }

    fun cancelUser(requestId: String? = null): CwPending? = synchronized(lock) {
        val current = pending ?: return null
        if (requestId != null && current.requestId != requestId) return null
        pending = null
        closeLocked(current.requestId)
        current
    }

    fun cancelForSession(peerId: String, token: String, generation: Long): CwPending? = synchronized(lock) {
        val current = pending ?: return null
        if (!sameSession(current, peerId, token, generation)) return null
        pending = null
        closeLocked(current.requestId)
        current
    }

    fun cancelForProfile(
        peerId: String,
        token: String,
        generation: Long,
        profile: ProfileSnapshot?,
    ): CwPending? = synchronized(lock) {
        val current = pending ?: return null
        if (!sameSession(current, peerId, token, generation)) return null
        if (current.profile == profile) return null
        pending = null
        closeLocked(current.requestId)
        current
    }

    fun expire(nowMs: Long): CwPending? = synchronized(lock) {
        val current = pending ?: return null
        if (nowMs < current.deadlineMs) return null
        pending = null
        closeLocked(current.requestId)
        current
    }

    fun recordResult(
        peerId: String,
        token: String,
        generation: Long,
        result: ContinueWatchingResult,
    ): CwPhoneResult? = synchronized(lock) {
        val current = pending ?: return null
        if (current.requestId != result.requestId) return null
        if (!sameSession(current, peerId, token, generation)) return null
        if (current.requestId in closedRequestIds) return null
        pending = null
        closeLocked(current.requestId)
        CwPhoneResult(current, result.code)
    }

    fun acceptHandoffReceipt(
        peerId: String,
        token: String,
        generation: Long,
        handoffId: String,
        correlationId: String,
        headerId: Int,
        episodeParentId: Int,
        episodeId: Int,
        episode: Int,
        season: Int?,
        profile: ProfileSnapshot?,
    ): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (current.requestId != correlationId) return false
        if (!sameSession(current, peerId, token, generation)) return false
        if (current.profile != profile) return false
        if (current.requestId in closedRequestIds) return false
        if (current.boundHandoffId != null) return false
        if (!matchesExpected(current, headerId, episodeParentId, episodeId, episode, season)) return false
        pending = current.copy(boundHandoffId = handoffId)
        true
    }

    fun checkBeforeWrite(
        peerId: String,
        token: String,
        generation: Long,
        handoffId: String,
        correlationId: String,
        headerId: Int,
        episodeParentId: Int,
        episodeId: Int,
        episode: Int,
        season: Int?,
        profile: ProfileSnapshot?,
    ): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (current.requestId != correlationId) return false
        if (current.boundHandoffId != handoffId) return false
        if (!sameSession(current, peerId, token, generation)) return false
        if (current.profile != profile) return false
        if (current.requestId in closedRequestIds) return false
        matchesExpected(current, headerId, episodeParentId, episodeId, episode, season)
    }

    fun claimNavigation(
        peerId: String,
        token: String,
        generation: Long,
        handoffId: String,
        correlationId: String,
        headerId: Int,
        episodeParentId: Int,
        episodeId: Int,
        episode: Int,
        season: Int?,
        profile: ProfileSnapshot?,
    ): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (current.requestId != correlationId) return false
        if (current.boundHandoffId != handoffId) return false
        if (!sameSession(current, peerId, token, generation)) return false
        if (current.profile != profile) return false
        if (current.requestId in closedRequestIds) return false
        if (!matchesExpected(current, headerId, episodeParentId, episodeId, episode, season)) return false
        pending = null
        closeLocked(current.requestId)
        true
    }

    private fun matchesExpected(
        pending: CwPending,
        headerId: Int,
        episodeParentId: Int,
        episodeId: Int,
        episode: Int,
        season: Int?,
    ): Boolean =
        headerId == pending.parentId &&
            episodeParentId == pending.parentId &&
            episodeId == pending.episodeId &&
            episode == pending.episode &&
            season == pending.season

    fun noteAcceptedSender(parentId: Int, peerId: String) {
        synchronized(lock) {
            if (peerId.isBlank()) return
            senderByParent.remove(parentId)
            senderByParent[parentId] = peerId
            while (senderByParent.size > MAX_SENDERS) {
                val oldest = senderByParent.keys.firstOrNull() ?: break
                senderByParent.remove(oldest)
            }
        }
    }

    fun pendingForTest(): CwPending? = synchronized(lock) { pending }

    fun pendingHandoffBound(): String? = synchronized(lock) { pending?.boundHandoffId }

    fun isRequestPending(requestId: String): Boolean = synchronized(lock) {
        pending?.requestId == requestId && requestId !in closedRequestIds
    }

    fun isClosedForTest(requestId: String): Boolean = synchronized(lock) {
        requestId in closedRequestIds
    }

    private fun sameSession(
        pending: CwPending,
        peerId: String,
        token: String,
        generation: Long,
    ): Boolean =
        pending.phone.peerId == peerId &&
            pending.phone.sessionToken == token &&
            pending.phone.sessionGeneration == generation

    private fun closeLocked(requestId: String) {
        closedRequestIds.add(requestId)
        while (closedRequestIds.size > MAX_CLOSED) {
            val oldest = closedRequestIds.firstOrNull() ?: break
            closedRequestIds.remove(oldest)
        }
    }

    private companion object {
        const val MAX_SENDERS = 128
        const val MAX_CLOSED = 64
        val LIVE_ORDER: Comparator<CwLivePhone> =
            compareBy<CwLivePhone> { it.connectionOrder }.thenBy { it.peerId }
    }
}
