package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.TvPlayerCommandDecision
import com.lagradost.cloudstream3.lanlink.remote.TvPlayerCommandGate
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteText
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteValidation
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import java.util.UUID

/** Stable per-player identity key; playerIdentity distinguishes same-episode reloads/source swaps. */
internal fun playerGenerationKey(
    itemId: Int,
    title: String,
    episode: String?,
    playerIdentity: Int,
): String = "$itemId|$title|${episode.orEmpty()}|$playerIdentity"

/** Read/command seam implemented by the H4 remotePort; only accessed on the main thread. */
internal interface PlayerRemoteSource {
    fun displayKey(): String
    fun buildSnapshot(playerGen: String, seq: Long, tvName: String): PlayerSnapshot
    fun executePlayerCommand(command: PlayerCommand): Boolean
    fun executePlayerOptionCommand(command: PlayerOptionCommand): Boolean = false
    fun executePlayerVolumeCommand(command: PlayerVolumeCommand): Boolean
    fun attachVolumeMonitor(onChanged: () -> Unit)
    fun detachVolumeMonitor()
    fun attachArtworkListener(listener: (() -> Unit)?)
    fun posterMetadata(): PlayerArtwork.Metadata? = null
}

/**
 * Pure TV-side snapshot and command controller. Generation changes invalidate old commands;
 * snapshots are emitted on attach/change while playing samples are produced every tick.
 */
internal class PlayerBridgeController(
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {},
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val heartbeatIntervalMs: Long = 5_000L,
    private val episodeUi: () -> EpisodeNavUi = { EpisodeNavUi() },
) {
    private val commandGate = TvPlayerCommandGate()
    private var source: PlayerRemoteSource? = null
    private var tvName: String = "TV"
    private var generation: String? = null
    private var seq: Long = 0L
    private var lastDisplayKey: String? = null
    private var lastSnapshot: PlayerSnapshot? = null
    private var lastEmitAtMs: Long = 0L

    private fun withEpisodeUi(snapshot: PlayerSnapshot): PlayerSnapshot {
        val ui = if (snapshot.active) episodeUi() else EpisodeNavUi()
        return snapshot.copy(
            hasPrev = ui.hasPrev,
            hasNext = ui.hasNext,
            nextTitle = ui.nextTitle,
            countdownSeconds = ui.countdownSeconds,
            findingTitle = ui.findingTitle,
            episodeNotice = ui.episodeNotice,
            expectingNext = ui.expectingNext,
        )
    }

    fun attach(newSource: PlayerRemoteSource, tvName: String): PlayerSnapshot {
        val cleanedTvName = PlayerRemoteText.cleanLabel(
            tvName,
            PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES,
        ) ?: "TV"
        val nextGen = newId()
        source = newSource
        this.tvName = cleanedTvName
        generation = nextGen
        seq = 0L
        lastDisplayKey = newSource.displayKey()
        commandGate.observeGeneration(nextGen)
        val snapshot = withEpisodeUi(newSource.buildSnapshot(nextGen, seq, cleanedTvName).normalized())
        lastSnapshot = snapshot
        lastEmitAtMs = nowMs()
        return snapshot
    }

    fun detach(oldSource: PlayerRemoteSource): PlayerSnapshot? {
        if (source !== oldSource) return null
        val gen = generation ?: return null
        seq += 1L
        val inactive = PlayerSnapshot(
            playerGen = gen,
            seq = seq,
            active = false,
            playing = false,
            buffering = false,
            positionMs = 0L,
            durationMs = 0L,
            title = null,
            episodeLabel = null,
            tvName = lastSnapshot?.tvName ?: tvName,
            capabilities = emptyList(),
        )
        lastSnapshot = inactive
        source = null
        generation = null
        lastDisplayKey = null
        lastEmitAtMs = nowMs()
        commandGate.observeGeneration(null)
        return inactive
    }

    /** Drops controller ownership without building a snapshot when no session needs one. */
    fun clearSource() {
        source = null
        generation = null
        lastDisplayKey = null
        lastSnapshot = null
        lastEmitAtMs = nowMs()
        commandGate.observeGeneration(null)
    }

    /** Rotates the generation immediately if the source/episode/player identity changed. */
    fun refreshGeneration(): PlayerSnapshot? {
        val src = source ?: return null
        val key = src.displayKey()
        if (key == lastDisplayKey) return null
        return rotateGeneration(src, key)
    }

    /**
     * Real changes are returned immediately; while playing with no other change a 5 s heartbeat
     * is returned instead of resending on every 1 s sample tick. Paused unchanged returns null.
     */
    fun sample(): PlayerSnapshot? {
        val src = source ?: return null
        val gen = generation ?: return null
        val key = src.displayKey()
        if (key != lastDisplayKey) {
            return rotateGeneration(src, key)
        }
        val previous = lastSnapshot
        val candidate = withEpisodeUi(src.buildSnapshot(gen, seq, tvName).normalized())
        val now = nowMs()
        val changed = previous == null || !sameState(previous, candidate)
        val heartbeatDue = candidate.playing &&
            now - lastEmitAtMs >= heartbeatIntervalMs
        if (!changed && !heartbeatDue) return null
        seq += 1L
        val next = candidate.copy(seq = seq)
        lastSnapshot = next
        lastEmitAtMs = now
        return next
    }

    /** Snapshot for session attach (or forced refresh); null when no player is attached. */
    fun forceSnapshot(): PlayerSnapshot? {
        val src = source ?: return null
        val gen = generation ?: return null
        val key = src.displayKey()
        if (key != lastDisplayKey) {
            return rotateGeneration(src, key)
        }
        seq += 1L
        val next = withEpisodeUi(src.buildSnapshot(gen, seq, tvName).normalized())
        lastSnapshot = next
        lastEmitAtMs = nowMs()
        return next
    }

    /** Inactive snapshot with a fresh random generation, sent when a session attaches without a player. */
    fun idleSnapshot(): PlayerSnapshot = PlayerSnapshot(
        playerGen = newId(),
        seq = 0L,
        active = false,
        playing = false,
        buffering = false,
        positionMs = 0L,
        durationMs = 0L,
        title = null,
        episodeLabel = null,
        tvName = tvName,
        capabilities = emptyList(),
    )

    /** Executes an already-decoded command after the caller's live grant check. */
    fun executeCommand(command: PlayerCommand, authorized: () -> Boolean): Boolean {
        if (!authorized()) {
            log("player-command drop reason=unauthorized")
            return false
        }
        // Refresh/rotate before the gate so an episode/reload/source change cannot be acted on
        // with the old generation even before the next periodic sample.
        refreshGeneration()
        try {
            PlayerRemoteValidation.validateCommand(command)
        } catch (_: IllegalArgumentException) {
            log("player-command drop reason=invalid")
            return false
        }
        val decision = commandGate.decide(generation, command)
        if (decision != TvPlayerCommandDecision.ACCEPTED) {
            val reason = when (decision) {
                TvPlayerCommandDecision.STALE_GENERATION -> "stale_generation"
                TvPlayerCommandDecision.DUPLICATE_ID -> "duplicate_id"
                TvPlayerCommandDecision.ACCEPTED -> "accepted"
            }
            log("player-command drop reason=$reason")
            return false
        }
        val src = source
        if (src == null || generation == null) {
            log("player-command drop reason=no_player")
            return false
        }
        val ok = try {
            src.executePlayerCommand(command)
        } catch (_: Throwable) {
            false
        }
        log("player-command action=${command.action.name} result=${if (ok) "ok" else "failed"}")
        return ok
    }

    /** Executes an already-decoded B option command after the caller's live grant check. */
    fun executeOptionCommand(command: PlayerOptionCommand, authorized: () -> Boolean): Boolean {
        if (!authorized()) {
            log("player-option drop reason=unauthorized")
            return false
        }
        refreshGeneration()
        try {
            PlayerRemoteValidation.validateOptionCommand(command)
        } catch (_: IllegalArgumentException) {
            log("player-option drop reason=invalid")
            return false
        }
        val decision = commandGate.decide(generation, command.id, command.playerGen)
        if (decision != TvPlayerCommandDecision.ACCEPTED) {
            val reason = when (decision) {
                TvPlayerCommandDecision.STALE_GENERATION -> "stale_generation"
                TvPlayerCommandDecision.DUPLICATE_ID -> "duplicate_id"
                TvPlayerCommandDecision.ACCEPTED -> "accepted"
            }
            log("player-option drop reason=$reason")
            return false
        }
        val src = source
        if (src == null || generation == null) {
            log("player-option drop reason=no_player")
            return false
        }
        val ok = try {
            src.executePlayerOptionCommand(command)
        } catch (_: Throwable) {
            false
        }
        log("player-option group=${command.group.name} result=${if (ok) "ok" else "failed"}")
        return ok
    }

    /** Executes an already-decoded C system-volume command after the caller's live grant check. */
    fun executeVolumeCommand(command: PlayerVolumeCommand, authorized: () -> Boolean): Boolean {
        if (!authorized()) {
            log("player-volume drop reason=unauthorized")
            return false
        }
        refreshGeneration()
        try {
            PlayerRemoteValidation.validateVolumeCommand(command)
        } catch (_: IllegalArgumentException) {
            log("player-volume drop reason=invalid")
            return false
        }
        val decision = commandGate.decide(generation, command.id, command.playerGen)
        if (decision != TvPlayerCommandDecision.ACCEPTED) {
            val reason = when (decision) {
                TvPlayerCommandDecision.STALE_GENERATION -> "stale_generation"
                TvPlayerCommandDecision.DUPLICATE_ID -> "duplicate_id"
                TvPlayerCommandDecision.ACCEPTED -> "accepted"
            }
            log("player-volume drop reason=$reason")
            return false
        }
        val src = source
        if (src == null || generation == null) {
            log("player-volume drop reason=no_player")
            return false
        }
        val ok = try {
            src.executePlayerVolumeCommand(command)
        } catch (_: Throwable) {
            false
        }
        log("player-volume result=${if (ok) "ok" else "failed"}")
        return ok
    }

    /** Validates/gates a 1B episode command, then runs [action] after the same generation checks. */
    fun executeEpisodeCommand(
        command: PlayerEpisodeCommand,
        authorized: () -> Boolean,
        action: () -> Boolean,
    ): Boolean {
        if (!authorized()) {
            log("player-episode drop reason=unauthorized")
            return false
        }
        refreshGeneration()
        try {
            PlayerRemoteValidation.validateEpisodeCommand(command)
        } catch (_: IllegalArgumentException) {
            log("player-episode drop reason=invalid")
            return false
        }
        val decision = commandGate.decide(generation, command.id, command.playerGen)
        if (decision != TvPlayerCommandDecision.ACCEPTED) {
            val reason = when (decision) {
                TvPlayerCommandDecision.STALE_GENERATION -> "stale_generation"
                TvPlayerCommandDecision.DUPLICATE_ID -> "duplicate_id"
                TvPlayerCommandDecision.ACCEPTED -> "accepted"
            }
            log("player-episode drop reason=$reason")
            return false
        }
        if (source == null || generation == null) {
            log("player-episode drop reason=no_player")
            return false
        }
        val ok = try { action() } catch (_: Throwable) { false }
        log("player-episode action=${command.action.name} result=${if (ok) "ok" else "failed"}")
        return ok
    }

    private fun rotateGeneration(src: PlayerRemoteSource, key: String): PlayerSnapshot {
        val nextGen = newId()
        generation = nextGen
        seq = 0L
        lastDisplayKey = key
        commandGate.observeGeneration(nextGen)
        val snapshot = withEpisodeUi(src.buildSnapshot(nextGen, seq, tvName).normalized())
        lastSnapshot = snapshot
        lastEmitAtMs = nowMs()
        return snapshot
    }

    private fun sameState(a: PlayerSnapshot, b: PlayerSnapshot): Boolean =
        a.active == b.active &&
            a.playing == b.playing &&
            a.buffering == b.buffering &&
            a.positionMs == b.positionMs &&
            a.durationMs == b.durationMs &&
            a.title == b.title &&
            a.episodeLabel == b.episodeLabel &&
            a.tvName == b.tvName &&
            a.capabilities == b.capabilities &&
            a.artworkBase64 == b.artworkBase64 &&
            a.sourceOptions == b.sourceOptions &&
            a.selectedSourceId == b.selectedSourceId &&
            a.subtitleOptions == b.subtitleOptions &&
            a.selectedSubtitleId == b.selectedSubtitleId &&
            a.audioOptions == b.audioOptions &&
            a.selectedAudioId == b.selectedAudioId &&
            a.qualityOptions == b.qualityOptions &&
            a.selectedQualityId == b.selectedQualityId &&
            a.volume == b.volume &&
            a.hasPrev == b.hasPrev &&
            a.hasNext == b.hasNext &&
            a.nextTitle == b.nextTitle &&
            a.countdownSeconds == b.countdownSeconds &&
            a.findingTitle == b.findingTitle &&
            a.episodeNotice == b.episodeNotice
}
