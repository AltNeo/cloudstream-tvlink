package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import kotlin.math.abs
import java.util.UUID

/** Exact live phone session binding for player snapshots/commands. */
data class PlayerRemoteSession(
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
    val tvName: String,
) {
    fun sameSession(other: PlayerRemoteSession): Boolean =
        peerId == other.peerId &&
            sessionToken == other.sessionToken &&
            sessionGeneration == other.sessionGeneration

    override fun toString(): String =
        "PlayerRemoteSession(peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

/** Immutable UI state for the phone media bar and sheet. */
data class PlayerRemoteView(
    val visible: Boolean = false,
    val reconnecting: Boolean = false,
    val tvName: String = "TV",
    val active: Boolean = false,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String? = null,
    val episodeLabel: String? = null,
    val playerGen: String? = null,
    val pendingAction: PlayerAction? = null,
    val failed: Boolean = false,
    val canPlayPause: Boolean = false,
    val canSeek: Boolean = false,
    val artworkBase64: String? = null,
    val sourceOptions: List<PlayerOption> = emptyList(),
    val selectedSourceId: Long? = null,
    val subtitleOptions: List<PlayerOption> = emptyList(),
    val selectedSubtitleId: Long? = null,
    val audioOptions: List<PlayerOption> = emptyList(),
    val selectedAudioId: Long? = null,
    val qualityOptions: List<PlayerOption> = emptyList(),
    val selectedQualityId: Long? = null,
    val pendingOptionGroup: PlayerOptionGroup? = null,
    val pendingOptionId: Long? = null,
    val volume: PlayerVolume? = null,
    val pendingVolumeLevel: Int? = null,
    val hasPrev: Boolean = false,
    val hasNext: Boolean = false,
    val nextTitle: String? = null,
    val countdownSeconds: Int? = null,
    val findingTitle: String? = null,
    val episodeNotice: String? = null,
    val pendingEpisodeAction: PlayerEpisodeAction? = null,
    /** TV reports it is prefetching/counting down/finding the next episode. */
    val expectingNextFromTv: Boolean = false,
) {
    val pending: Boolean get() =
        pendingAction != null || pendingOptionGroup != null || pendingVolumeLevel != null ||
            pendingEpisodeAction != null

    /** True while the TV is expecting/asking for a next episode (keeps lock-screen holds active). */
    val expectingNext: Boolean get() =
        expectingNextFromTv || countdownSeconds != null || findingTitle != null ||
            pendingEpisodeAction != null

    fun optionsFor(group: PlayerOptionGroup): List<PlayerOption> = when (group) {
        PlayerOptionGroup.source -> sourceOptions
        PlayerOptionGroup.subtitles -> subtitleOptions
        PlayerOptionGroup.audio -> audioOptions
        PlayerOptionGroup.quality -> qualityOptions
    }

    fun selectedOptionId(group: PlayerOptionGroup): Long? = when (group) {
        PlayerOptionGroup.source -> selectedSourceId
        PlayerOptionGroup.subtitles -> selectedSubtitleId
        PlayerOptionGroup.audio -> selectedAudioId
        PlayerOptionGroup.quality -> selectedQualityId
    }
}

/** Bounded truthful confirmation metric for one issued command. */
data class PlayerRemoteConfirmation(
    val action: PlayerAction,
    val issuedAtMs: Long,
    val confirmedAtMs: Long,
) {
    val elapsedMs: Long get() = (confirmedAtMs - issuedAtMs).coerceIn(0L, MAX_REPORTED_MS)
    override fun toString(): String = "PlayerRemoteConfirmation(action=$action, elapsedMs=$elapsedMs)"

    private companion object {
        const val MAX_REPORTED_MS = 60_000L
    }
}

data class OutgoingPlayerCommand(
    val command: PlayerCommand,
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "OutgoingPlayerCommand(command=$command, peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

data class OutgoingPlayerOptionCommand(
    val command: PlayerOptionCommand,
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "OutgoingPlayerOptionCommand(command=$command, peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

data class OutgoingPlayerVolumeCommand(
    val command: PlayerVolumeCommand,
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "OutgoingPlayerVolumeCommand(command=$command, peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

data class OutgoingPlayerEpisodeCommand(
    val command: PlayerEpisodeCommand,
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "OutgoingPlayerEpisodeCommand(command=$command, peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

/**
 * Pure phone-side player state machine: exact-session binding, latest snapshot per generation,
 * 5 s pending failure and 10 s reconnect retention. No optimistic state changes.
 */
class PhonePlayerRemote(
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val pendingTimeoutMs: Long = 5_000L,
    private val reconnectRetentionMs: Long = 10_000L,
) {
    private data class PendingOption(
        val commandId: String,
        val startedAtMs: Long,
        val group: PlayerOptionGroup,
        val optionId: Long,
    )

    private data class Pending(
        val commandId: String,
        val startedAtMs: Long,
        val action: PlayerAction,
        val arg: Long?,
        val baselineGen: String,
        val baselineSeq: Long,
        val skipConfirm: Boolean,
    )

    private data class PendingVolume(
        val commandId: String,
        val startedAtMs: Long,
        val level: Int,
    )

    private data class PendingEpisode(
        val commandId: String,
        val startedAtMs: Long,
        val action: PlayerEpisodeAction,
    )

    var view: PlayerRemoteView = PlayerRemoteView()
        private set

    private var session: PlayerRemoteSession? = null
    private var currentGen: String? = null
    private var lastSeq: Long = -1L
    private val retiredGens = LinkedHashSet<String>()
    private var pending: Pending? = null
    private var pendingOption: PendingOption? = null
    private var pendingVolume: PendingVolume? = null
    private var pendingEpisode: PendingEpisode? = null

    /** Latest-wins: newest volume target waiting for the in-flight one to be confirmed or time out. */
    private var queuedVolume: Int? = null
    private var latencyCandidate: Pending? = null
    private var pendingConfirmation: PlayerRemoteConfirmation? = null
    private var skippedConfirmation: PlayerAction? = null
    private var disconnectDeadlineMs: Long? = null
    private var lastSnapshotPositionMs: Long = 0L
    private var lastSnapshotAtMs: Long = 0L

    fun onSessionConnected(next: PlayerRemoteSession, nowMs: Long): Boolean {
        val current = session
        if (current != null && current.sameSession(next)) return false
        // A new exact session must accept the TV's fresh snapshot before any control is allowed;
        // old generation/sequence state never carries over to the replacement session.
        session = next
        currentGen = null
        lastSeq = -1L
        retiredGens.clear()
        pending = null
        pendingOption = null
        pendingVolume = null
        pendingEpisode = null
        queuedVolume = null
        latencyCandidate = null
        pendingConfirmation = null
        skippedConfirmation = null
        disconnectDeadlineMs = null
        if (!view.visible) return false
        val updated = view.copy(
            reconnecting = true,
            pendingAction = null,
            pendingOptionGroup = null,
            pendingOptionId = null,
            pendingVolumeLevel = null,
            pendingEpisodeAction = null,
            failed = false,
            tvName = next.tvName.ifBlank { view.tvName },
        )
        if (updated == view) return false
        view = updated
        return true
    }

    fun onSessionDisconnected(old: PlayerRemoteSession, nowMs: Long): Boolean {
        val current = session
        if (current == null || !current.sameSession(old)) return false
        session = null
        currentGen = null
        lastSeq = -1L
        retiredGens.clear()
        pending = null
        pendingOption = null
        pendingVolume = null
        pendingEpisode = null
        queuedVolume = null
        latencyCandidate = null
        pendingConfirmation = null
        skippedConfirmation = null
        if (!view.visible) {
            disconnectDeadlineMs = null
            return false
        }
        disconnectDeadlineMs = nowMs + reconnectRetentionMs
        val updated = view.copy(
            reconnecting = true,
            pendingAction = null,
            pendingOptionGroup = null,
            pendingOptionId = null,
            pendingVolumeLevel = null,
            pendingEpisodeAction = null,
            failed = false,
        )
        if (updated == view) return false
        view = updated
        return true
    }

    fun onSnapshot(target: PlayerRemoteSession, rawSnapshot: PlayerSnapshot, nowMs: Long): Boolean {
        val snapshot = rawSnapshot.normalized()
        val current = session
        if (current == null || !current.sameSession(target)) return false
        if (snapshot.playerGen in retiredGens) return false
        if (snapshot.playerGen == currentGen) {
            if (snapshot.seq <= lastSeq) return false
        } else {
            currentGen?.let { previous ->
                retiredGens.add(previous)
                while (retiredGens.size > MAX_RETIRED_GENERATIONS) {
                    retiredGens.remove(retiredGens.first())
                }
            }
            currentGen = snapshot.playerGen
        }
        lastSeq = snapshot.seq
        lastSnapshotPositionMs = if (snapshot.active) snapshot.positionMs else 0L
        lastSnapshotAtMs = nowMs
        pending = null
        pendingOption = null
        pendingVolume = null
        pendingEpisode = null
        disconnectDeadlineMs = null
        val candidate = latencyCandidate
        if (candidate != null) {
            if (!snapshot.active) {
                latencyCandidate = null
            } else if (snapshot.playerGen != candidate.baselineGen) {
                latencyCandidate = null
            } else if (snapshot.seq > candidate.baselineSeq &&
                matchesConfirmation(candidate, snapshot)
            ) {
                if (candidate.skipConfirm) {
                    // The state already matched at click time, so this snapshot cannot prove the
                    // action caused it. Report a skipped confirmation instead of a success metric.
                    skippedConfirmation = candidate.action
                } else {
                    pendingConfirmation = PlayerRemoteConfirmation(
                        action = candidate.action,
                        issuedAtMs = candidate.startedAtMs,
                        confirmedAtMs = nowMs,
                    )
                }
                latencyCandidate = null
            }
        }
        if (!snapshot.active) {
            val next = PlayerRemoteView(
                visible = false,
                tvName = snapshot.tvName ?: current.tvName.ifBlank { view.tvName },
            )
            if (next == view) return false
            view = next
            return true
        }
        val tvName = snapshot.tvName?.takeIf { it.isNotBlank() }
            ?: current.tvName.takeIf { it.isNotBlank() }
            ?: view.tvName.ifBlank { "TV" }
        val next = PlayerRemoteView(
            visible = true,
            reconnecting = false,
            tvName = tvName,
            active = true,
            playing = snapshot.playing,
            buffering = snapshot.buffering,
            positionMs = snapshot.positionMs,
            durationMs = snapshot.durationMs,
            title = snapshot.title,
            episodeLabel = snapshot.episodeLabel,
            playerGen = snapshot.playerGen,
            pendingAction = null,
            failed = false,
            canPlayPause = snapshot.capabilities.contains("playPause"),
            canSeek = snapshot.capabilities.contains("seek"),
            artworkBase64 = snapshot.artworkBase64,
            sourceOptions = snapshot.sourceOptions,
            selectedSourceId = snapshot.selectedSourceId,
            subtitleOptions = snapshot.subtitleOptions,
            selectedSubtitleId = snapshot.selectedSubtitleId,
            audioOptions = snapshot.audioOptions,
            selectedAudioId = snapshot.selectedAudioId,
            qualityOptions = snapshot.qualityOptions,
            selectedQualityId = snapshot.selectedQualityId,
            volume = snapshot.volume,
            hasPrev = snapshot.hasPrev,
            hasNext = snapshot.hasNext,
            nextTitle = snapshot.nextTitle,
            countdownSeconds = snapshot.countdownSeconds,
            findingTitle = snapshot.findingTitle,
            episodeNotice = snapshot.episodeNotice,
            expectingNextFromTv = snapshot.expectingNext,
        )
        if (next == view) return false
        view = next
        return true
    }

    /** True while a deadline or a visible playing bar needs the 250 ms phone ticker. */
    fun needsTicker(): Boolean =
        pending != null || pendingOption != null || pendingVolume != null || pendingEpisode != null ||
            latencyCandidate != null || disconnectDeadlineMs != null ||
            (view.visible && view.playing && !view.reconnecting)

    private fun projectedPositionMs(nowMs: Long): Long {
        val base = lastSnapshotPositionMs
        val elapsed = (nowMs - lastSnapshotAtMs).coerceAtLeast(0L)
        val projected = if (base > Long.MAX_VALUE - elapsed) Long.MAX_VALUE else base + elapsed
        return if (view.durationMs > 0L) {
            projected.coerceAtMost(view.durationMs)
        } else {
            projected.coerceAtMost(PlayerRemoteLimits.MAX_POSITION_MS)
        }
    }

    fun tick(nowMs: Long): Boolean {
        var changed = false
        if (view.visible && view.playing && !view.reconnecting) {
            val projected = projectedPositionMs(nowMs)
            if (projected != view.positionMs) {
                view = view.copy(positionMs = projected)
                changed = true
            }
        }
        val activePending = pending
        if (activePending != null && nowMs >= activePending.startedAtMs + pendingTimeoutMs) {
            pending = null
            view = view.copy(pendingAction = null, failed = true)
            changed = true
        }
        val activeOption = pendingOption
        if (activeOption != null && nowMs >= activeOption.startedAtMs + pendingTimeoutMs) {
            pendingOption = null
            view = view.copy(pendingOptionGroup = null, pendingOptionId = null, failed = true)
            changed = true
        }
        val activeVolume = pendingVolume
        if (activeVolume != null && nowMs >= activeVolume.startedAtMs + pendingTimeoutMs) {
            pendingVolume = null
            view = view.copy(pendingVolumeLevel = null, failed = true)
            changed = true
        }
        val activeEpisode = pendingEpisode
        if (activeEpisode != null && nowMs >= activeEpisode.startedAtMs + pendingTimeoutMs) {
            pendingEpisode = null
            view = view.copy(pendingEpisodeAction = null, failed = true)
            changed = true
        }
        val candidate = latencyCandidate
        if (candidate != null && nowMs >= candidate.startedAtMs + pendingTimeoutMs) {
            latencyCandidate = null
        }
        val deadline = disconnectDeadlineMs
        if (session == null && deadline != null && nowMs >= deadline) {
            disconnectDeadlineMs = null
            if (view.visible) {
                view = PlayerRemoteView(visible = false, tvName = view.tvName)
                changed = true
            }
        }
        return changed
    }

    fun takeConfirmation(): PlayerRemoteConfirmation? {
        val confirmation = pendingConfirmation
        pendingConfirmation = null
        return confirmation
    }

    /** One-shot action whose confirmation was truthfully skipped because its baseline matched. */
    fun takeSkippedConfirmation(): PlayerAction? {
        val action = skippedConfirmation
        skippedConfirmation = null
        return action
    }

    private fun matchesConfirmation(pending: Pending, snapshot: PlayerSnapshot): Boolean =
        when (pending.action) {
            PlayerAction.play -> snapshot.playing
            PlayerAction.pause -> !snapshot.playing
            PlayerAction.seekTo -> {
                val arg = pending.arg ?: return false
                val expected = PlayerRemoteSeek.clamp(arg, snapshot.durationMs) ?: return false
                abs(snapshot.positionMs - expected) <= SEEK_CONFIRM_TOLERANCE_MS
            }
        }

    private companion object {
        const val MAX_RETIRED_GENERATIONS = 16
        const val SEEK_CONFIRM_TOLERANCE_MS = 1_000L
    }

    fun issueOptionCommand(
        group: PlayerOptionGroup,
        optionId: Long,
        nowMs: Long,
    ): OutgoingPlayerOptionCommand? {
        val liveSession = session ?: return null
        val gen = currentGen ?: return null
        if (!view.visible || !view.active || view.reconnecting ||
            pending != null || pendingOption != null || pendingVolume != null || pendingEpisode != null
        ) return null
        val options = view.optionsFor(group)
        val option = options.firstOrNull { it.id == optionId } ?: return null
        if (option.disabledReason != null) return null
        if (view.selectedOptionId(group) == optionId) return null
        val command = PlayerOptionCommand(
            id = newId(),
            playerGen = gen,
            group = group,
            optionId = optionId,
        )
        pendingOption = PendingOption(command.id, nowMs, group, optionId)
        view = view.copy(
            pendingOptionGroup = group,
            pendingOptionId = optionId,
            failed = false,
        )
        return OutgoingPlayerOptionCommand(
            command = command,
            peerId = liveSession.peerId,
            sessionToken = liveSession.sessionToken,
            sessionGeneration = liveSession.sessionGeneration,
        )
    }

    /** Newest queued volume target, once the previous command is confirmed or timed out. */
    fun takeQueuedVolume(nowMs: Long): OutgoingPlayerVolumeCommand? {
        val level = queuedVolume ?: return null
        if (pendingVolume != null) return null
        queuedVolume = null
        return issueVolumeCommand(level, nowMs)
    }

    fun issueVolumeCommand(level: Int, nowMs: Long): OutgoingPlayerVolumeCommand? {
        val liveSession = session ?: return null
        val gen = currentGen ?: return null
        if (pendingVolume != null && pending == null && pendingOption == null &&
            view.visible && view.active && !view.reconnecting
        ) {
            val inRange = view.volume?.let { level in it.min..it.max } == true
            if (inRange) {
                queuedVolume = level
                view = view.copy(pendingVolumeLevel = level)
            }
            return null
        }
        if (!view.visible || !view.active || view.reconnecting ||
            pending != null || pendingOption != null || pendingVolume != null || pendingEpisode != null
        ) return null
        val volume = view.volume ?: return null
        if (level !in volume.min..volume.max || level == volume.level) return null
        val command = PlayerVolumeCommand(
            id = newId(),
            playerGen = gen,
            level = level,
        )
        pendingVolume = PendingVolume(command.id, nowMs, level)
        view = view.copy(
            pendingAction = null,
            pendingOptionGroup = null,
            pendingOptionId = null,
            pendingVolumeLevel = level,
            failed = false,
        )
        return OutgoingPlayerVolumeCommand(
            command = command,
            peerId = liveSession.peerId,
            sessionToken = liveSession.sessionToken,
            sessionGeneration = liveSession.sessionGeneration,
        )
    }

    fun issueEpisodeCommand(action: PlayerEpisodeAction, nowMs: Long): OutgoingPlayerEpisodeCommand? {
        val liveSession = session ?: return null
        val gen = currentGen ?: return null
        if (!view.visible || !view.active || view.reconnecting ||
            pending != null || pendingOption != null || pendingVolume != null || pendingEpisode != null
        ) return null
        when (action) {
            PlayerEpisodeAction.previous -> if (!view.hasPrev) return null
            PlayerEpisodeAction.next -> if (!view.hasNext) return null
            PlayerEpisodeAction.playNow, PlayerEpisodeAction.cancel -> Unit
        }
        val command = PlayerEpisodeCommand(id = newId(), playerGen = gen, action = action)
        pendingEpisode = PendingEpisode(command.id, nowMs, action)
        view = view.copy(
            pendingAction = null,
            pendingOptionGroup = null,
            pendingOptionId = null,
            pendingVolumeLevel = null,
            pendingEpisodeAction = action,
            failed = false,
        )
        return OutgoingPlayerEpisodeCommand(
            command = command,
            peerId = liveSession.peerId,
            sessionToken = liveSession.sessionToken,
            sessionGeneration = liveSession.sessionGeneration,
        )
    }

    fun issueCommand(action: PlayerAction, arg: Long?, nowMs: Long): OutgoingPlayerCommand? {
        val liveSession = session ?: return null
        val gen = currentGen ?: return null
        if (!view.visible || !view.active || view.reconnecting ||
            pending != null || pendingOption != null || pendingVolume != null || pendingEpisode != null
        ) return null
        val normalizedArg: Long? = when (action) {
            PlayerAction.play, PlayerAction.pause -> {
                if (!view.canPlayPause || arg != null) return null
                null
            }
            PlayerAction.seekTo -> {
                if (!view.canSeek || arg == null) return null
                if (arg !in 0L..PlayerRemoteLimits.MAX_POSITION_MS) return null
                arg
            }
        }
        val command = PlayerCommand(
            id = newId(),
            playerGen = gen,
            action = action,
            arg = normalizedArg,
        )
        val baselineGen = gen
        val baselineSeq = lastSeq
        val skipConfirm = when (action) {
            PlayerAction.play -> view.playing
            PlayerAction.pause -> !view.playing
            PlayerAction.seekTo -> {
                val target = PlayerRemoteSeek.clamp(normalizedArg ?: return null, view.durationMs)
                target != null && abs(view.positionMs - target) <= SEEK_CONFIRM_TOLERANCE_MS
            }
        }
        val nextPending = Pending(
            commandId = command.id,
            startedAtMs = nowMs,
            action = action,
            arg = normalizedArg,
            baselineGen = baselineGen,
            baselineSeq = baselineSeq,
            skipConfirm = skipConfirm,
        )
        pending = nextPending
        latencyCandidate = nextPending
        pendingConfirmation = null
        skippedConfirmation = null
        view = view.copy(
            pendingAction = action,
            pendingOptionGroup = null,
            pendingOptionId = null,
            failed = false,
        )
        return OutgoingPlayerCommand(
            command = command,
            peerId = liveSession.peerId,
            sessionToken = liveSession.sessionToken,
            sessionGeneration = liveSession.sessionGeneration,
        )
    }
}
