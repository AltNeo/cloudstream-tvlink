package com.lagradost.cloudstream3.tvlink

import android.graphics.Bitmap
import android.util.Base64
import androidx.media3.common.Player
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteText
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.tvlink.player.PlayerArtwork
import com.lagradost.cloudstream3.tvlink.player.PlayerArtworkExecutor
import com.lagradost.cloudstream3.tvlink.player.EpisodeNeighborInfo
import com.lagradost.cloudstream3.tvlink.player.PlayerAudioLabel
import com.lagradost.cloudstream3.tvlink.player.PlayerOptionKeys
import com.lagradost.cloudstream3.tvlink.player.PlayerQualityTruth
import com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource
import com.lagradost.cloudstream3.tvlink.player.PlayerSourceSwitch
import com.lagradost.cloudstream3.tvlink.player.PlayerSubtitleLabel
import com.lagradost.cloudstream3.tvlink.player.PlayerSubtitleOrder
import com.lagradost.cloudstream3.tvlink.player.TvAudioVolumeMonitor
import com.lagradost.cloudstream3.tvlink.player.playerGenerationKey
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoTrack
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getImageBitmapFromUrl
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.Random
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private data class OptionRow<T>(
    val baseKey: String,
    val label: String,
    val reason: String? = null,
    val target: T? = null,
    val executable: Boolean = false,
    val selected: Boolean = false,
)

private sealed interface QualityChoice {
    data object Auto : QualityChoice
    data class Track(val track: VideoTrack) : QualityChoice
}

private data class SourceCacheRow(
    val firstIdentity: Int,
    val secondIdentity: Int,
    val second: ExtractorUri?,
    val source: String?,
    val name: String?,
    val url: String?,
    val referer: String?,
    val quality: Int,
    val headersHash: Int,
    val headersSize: Int,
    val extractorData: String?,
    val typeName: String?,
    val audioTracksHash: Int,
    val shouldUse: Boolean,
)

private data class SourceCacheKey(
    val rows: List<SourceCacheRow>,
    val selectedIdentity: Int,
    val selectedFirstIdentity: Int,
    val selectedSecondIdentity: Int,
)

private data class SubtitleCacheKey(
    val subs: Set<SubtitleData>,
    val selected: SubtitleData?,
    val preferred: List<String>,
)

private data class AudioCacheKey(
    val all: List<AudioTrack>,
    val current: AudioTrack?,
)

private data class QualityCacheKey(
    val all: List<VideoTrack>,
    val state: PlayerQualityTruth.State,
    val autoReason: String?,
)

private data class BuiltGroup(
    val options: List<PlayerOption>,
    val selectedId: Long?,
)

/**
 * P1.5a minimal player port hook: one-shot forced initial link, scoped per generator/session.
 * P2 adds the fenced remote control/read seam for the TV player bridge (H4).
 */
internal class PlayerRemotePort(
    private val fragment: GeneratorPlayer? = null,
) : PlayerRemoteSource {
    /**
     * Consumes the forced initial link for [generator] if armed; otherwise runs the
     * normal upstream [fallback] selection. Once consumed, later calls use [fallback].
     */
    fun initialLink(
        generator: VideoGenerator<*>?,
        fallback: () -> VideoLink?,
    ): VideoLink? = PlayerRemotePort.takeForcedInitialLink(generator) ?: fallback()

    override fun displayKey(): String {
        val f = fragment ?: return ""
        val (title, episode, id) = f.remoteDisplay()
        // media3 PlayerView.player is the per-load ExoPlayer; reload/source swap creates a new one.
        val playerIdentity = System.identityHashCode(f.playerView?.player)
        return playerGenerationKey(id, title, episode, playerIdentity)
    }

    override fun posterMetadata(): PlayerArtwork.Metadata? = fragment?.remotePoster()

    internal fun remoteEpisodeInfo(): EpisodeNeighborInfo =
        try { fragment?.remoteEpisodeNav() ?: EpisodeNeighborInfo() } catch (_: Throwable) { EpisodeNeighborInfo() }

    internal fun remoteNativePrev() {
        try { fragment?.remoteNativePrev() } catch (_: Throwable) {}
    }

    internal fun remoteNativeNext() {
        try { fragment?.remoteNativeNext() } catch (_: Throwable) {}
    }

    internal fun remotePositionMs(): Long = positionOf { fragment?.player?.getPosition() }
    internal fun remoteDurationMs(): Long = positionOf { fragment?.player?.getDuration() }
    internal fun remoteIsPlaying(): Boolean = try { fragment?.player?.getIsPlaying() == true } catch (_: Throwable) { false }

    override fun buildSnapshot(playerGen: String, seq: Long, tvName: String): PlayerSnapshot {
        val f = fragment
        if (f == null) {
            return PlayerSnapshot(
                playerGen = playerGen,
                seq = seq,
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
        }
        val player = f.player
        val playing = isActuallyPlaying(f)
        val buffering = try {
            f.currentPlayerStatus == CSPlayerLoading.IsBuffering
        } catch (_: Throwable) {
            false
        }
        val rawPosition = clampMedia(positionOf { player.getPosition() })
        val duration = clampMedia(positionOf { player.getDuration() })
        val position = if (duration > 0L) rawPosition.coerceAtMost(duration) else rawPosition
        val (rawTitle, rawEpisode, itemId) = f.remoteDisplay()
        val title = PlayerRemoteText.cleanLabel(rawTitle, PlayerRemoteLimits.MAX_TITLE_UTF8_BYTES)
        val episode = PlayerRemoteText.cleanLabel(rawEpisode, PlayerRemoteLimits.MAX_EPISODE_UTF8_BYTES)
        val artworkKey = "$itemId|${title.orEmpty()}|${episode.orEmpty()}"
        resetOptionsFor(playerGen)
        val options = buildOptions(f)
        val volume = try {
            volumeMonitor?.readVolume()
        } catch (_: Throwable) {
            null
        }
        return PlayerSnapshot(
            playerGen = playerGen,
            seq = seq,
            active = true,
            playing = playing,
            buffering = buffering,
            positionMs = position,
            durationMs = duration,
            title = title,
            episodeLabel = episode,
            tvName = PlayerRemoteText.cleanLabel(tvName, PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES),
            capabilities = listOf("playPause", "seek", "selectOptions"),
            artworkBase64 = artworkFor(artworkKey),
            sourceOptions = options.source,
            selectedSourceId = options.selectedSource,
            subtitleOptions = options.subtitles,
            selectedSubtitleId = options.selectedSubtitle,
            audioOptions = options.audio,
            selectedAudioId = options.selectedAudio,
            qualityOptions = options.quality,
            selectedQualityId = options.selectedQuality,
            volume = volume,
        ).normalized()
    }

    private data class BuiltOptions(
        val source: List<PlayerOption>,
        val selectedSource: Long?,
        val subtitles: List<PlayerOption>,
        val selectedSubtitle: Long?,
        val audio: List<PlayerOption>,
        val selectedAudio: Long?,
        val quality: List<PlayerOption>,
        val selectedQuality: Long?,
    )

    private data class AudioChoice(val language: String?, val id: String?, val formatIndex: Int?)

    private fun resetOptionsFor(playerGen: String) {
        if (optionGen == playerGen) return
        optionGen = playerGen
        usedOptionIds.clear()
        retiredOptionIds.clear()
        sourceIds.clear()
        subtitleIds.clear()
        audioIds.clear()
        qualityIds.clear()
        sourceTargets.clear()
        subtitleTargets.clear()
        audioTargets.clear()
        qualityTargets.clear()
        sourceCacheKey = null
        sourceBuilt = null
        subtitleCacheKey = null
        subtitleBuilt = null
        audioCacheKey = null
        audioBuilt = null
        qualityCacheKey = null
        qualityBuilt = null
    }

    private fun nextOptionId(): Long {
        var id: Long
        do {
            id = (optionRandom.nextInt(Int.MAX_VALUE - 1) + 1).toLong()
        } while (id in usedOptionIds || id in retiredOptionIds)
        usedOptionIds.add(id)
        while (usedOptionIds.size > MAX_TRACKED_OPTION_IDS) {
            val oldest = usedOptionIds.firstOrNull() ?: break
            usedOptionIds.remove(oldest)
            retiredOptionIds.add(oldest)
            trimRetiredIds()
        }
        return id
    }

    private fun trimRetiredIds() {
        while (retiredOptionIds.size > MAX_TRACKED_OPTION_IDS) {
            val oldest = retiredOptionIds.firstOrNull() ?: break
            retiredOptionIds.remove(oldest)
        }
    }

    private fun optionId(ids: MutableMap<String, Long>, key: String): Long =
        ids[key] ?: nextOptionId().also { ids[key] = it }

    private fun pruneOptionIds(ids: MutableMap<String, Long>, liveKeys: Set<String>) {
        val iterator = ids.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in liveKeys) {
                retiredOptionIds.add(entry.value)
                trimRetiredIds()
                iterator.remove()
            }
        }
    }

    private fun <T> planOptions(
        rows: List<OptionRow<T>>,
        ids: MutableMap<String, Long>,
    ): List<Pair<Long, OptionRow<T>>> {
        val keys = PlayerOptionKeys.unique(rows.map { it.baseKey })
        val result = ArrayList<Pair<Long, OptionRow<T>>>(rows.size)
        for (index in rows.indices) {
            result += optionId(ids, keys[index]) to rows[index]
        }
        pruneOptionIds(ids, keys.toHashSet())
        return result
    }

    private fun boundedWithSelected(items: List<Any>, max: Int, selected: Any?): List<IndexedValue<Any>> {
        val result = ArrayList<IndexedValue<Any>>()
        for ((index, item) in items.withIndex()) {
            if (result.size >= max) break
            result += IndexedValue(index, item)
        }
        if (selected != null && result.none { it.value == selected }) {
            val index = items.indexOf(selected)
            if (index >= 0) {
                if (result.size >= max) result.removeAt(result.size - 1)
                result += IndexedValue(index, selected)
            }
        }
        return result
    }

    private fun labelOr(raw: String?, fallback: String): String =
        PlayerRemoteText.cleanLabel(raw, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES) ?: fallback

    private fun buildOptions(f: GeneratorPlayer): BuiltOptions {
        val (rawLinks, selectedLink) = f.remoteLinkState()
        val sourceKey = SourceCacheKey(
            rows = rawLinks.map { (link, shouldUse) ->
                val first = link.first
                SourceCacheRow(
                    firstIdentity = System.identityHashCode(first),
                    secondIdentity = System.identityHashCode(link.second),
                    second = link.second,
                    source = first?.source,
                    name = first?.name,
                    url = first?.url,
                    referer = first?.referer,
                    quality = first?.quality ?: 0,
                    headersHash = first?.headers?.hashCode() ?: 0,
                    headersSize = first?.headers?.size ?: 0,
                    extractorData = first?.extractorData,
                    typeName = first?.type?.name,
                    audioTracksHash = first?.audioTracks?.hashCode() ?: 0,
                    shouldUse = shouldUse,
                )
            },
            selectedIdentity = System.identityHashCode(selectedLink),
            selectedFirstIdentity = System.identityHashCode(selectedLink?.first),
            selectedSecondIdentity = System.identityHashCode(selectedLink?.second),
        )
        val source = if (sourceCacheKey == sourceKey && sourceBuilt != null) {
            sourceBuilt!!
        } else {
            buildSourceOptions(rawLinks, selectedLink).also {
                sourceCacheKey = sourceKey
                sourceBuilt = it
            }
        }

        val (rawSubs, selectedSub) = f.remoteSubtitleState()
        val preferredSubtitleTags = PlayerSubtitleOrder.tvPreferredSubtitleTags()
        val subtitleKey = SubtitleCacheKey(rawSubs, selectedSub, preferredSubtitleTags)
        val subtitles = if (subtitleCacheKey == subtitleKey && subtitleBuilt != null) {
            subtitleBuilt!!
        } else {
            buildSubtitleOptions(rawSubs, selectedSub, preferredSubtitleTags).also {
                subtitleCacheKey = subtitleKey
                subtitleBuilt = it
            }
        }

        val tracks = f.player.getVideoTracks()
        val audioKey = AudioCacheKey(tracks.allAudioTracks, tracks.currentAudioTrack)
        val audio = if (audioCacheKey == audioKey && audioBuilt != null) {
            audioBuilt!!
        } else {
            buildAudioOptions(tracks.allAudioTracks, tracks.currentAudioTrack).also {
                audioCacheKey = audioKey
                audioBuilt = it
            }
        }

        val allVideos = tracks.allVideoTracks
        val mediaParameters = f.playerView?.player?.trackSelectionParameters
        val qualityState = PlayerQualityTruth.from(mediaParameters, allVideos)
        val autoReason = if (f.context == null) "Source unavailable" else null
        val qualityKey = QualityCacheKey(allVideos, qualityState, autoReason)
        val quality = if (qualityCacheKey == qualityKey && qualityBuilt != null) {
            qualityBuilt!!
        } else {
            buildQualityOptions(allVideos, qualityState, autoReason).also {
                qualityCacheKey = qualityKey
                qualityBuilt = it
            }
        }

        return BuiltOptions(
            source = source.options,
            selectedSource = source.selectedId,
            subtitles = subtitles.options,
            selectedSubtitle = subtitles.selectedId,
            audio = audio.options,
            selectedAudio = audio.selectedId,
            quality = quality.options,
            selectedQuality = quality.selectedId,
        )
    }

    private fun buildSourceOptions(
        rawLinks: List<Pair<VideoLink, Boolean>>,
        selectedLink: VideoLink?,
    ): BuiltGroup {
        val linkValues = rawLinks.map { it.first }
        val sourceRows = boundedWithSelected(linkValues, PlayerRemoteLimits.MAX_SOURCE_OPTIONS, selectedLink).map { entry ->
            val index = entry.index
            val pair = rawLinks[index]
            val link = pair.first
            val shouldUse = pair.second
            val name = link.first?.name ?: link.second?.name ?: ""
            val quality = link.first?.quality ?: 0
            val rawLabel = if (quality > 0) "$name · ${quality}p" else name
            val selected = link == selectedLink
            val reason = if (!shouldUse && !selected) "Hidden by profile" else null
            OptionRow(
                PlayerOptionKeys.sourceKey(link),
                labelOr(rawLabel, "Source ${index + 1}"),
                reason,
                link,
                reason == null,
                selected,
            )
        }
        val sourceOptions = ArrayList<PlayerOption>()
        val newSourceTargets = HashMap<Long, VideoLink>()
        var selectedSourceId: Long? = null
        for ((id, row) in planOptions(sourceRows, sourceIds)) {
            sourceOptions += PlayerOption(id, row.label, row.reason)
            if (row.executable) row.target?.let { newSourceTargets[id] = it }
            if (row.selected) selectedSourceId = id
        }
        sourceTargets.clear()
        sourceTargets.putAll(newSourceTargets)
        if (selectedSourceId == null) {
            selectedSourceId = sourceTargets.entries.firstOrNull { it.value == selectedLink }?.key
        }
        return BuiltGroup(sourceOptions, selectedSourceId)
    }

    private fun buildSubtitleOptions(
        rawSubs: Set<SubtitleData>,
        selectedSub: SubtitleData?,
        preferredTags: List<String>,
    ): BuiltGroup {
        val subsList = PlayerSubtitleOrder.orderForWire(
            rawSubs.toList(),
            selectedSub,
            preferredTags,
        )
        val subMax = (PlayerRemoteLimits.MAX_SUBTITLE_OPTIONS - 1).coerceAtLeast(0)
        val subtitleRows = ArrayList<OptionRow<SubtitleData>>()
        subtitleRows += OptionRow("off", "Off", null, null, true, selectedSub == null)
        for (entry in boundedWithSelected(subsList, subMax, selectedSub)) {
            val index = entry.index
            val sub = subsList[index]
            val rawLabel = PlayerSubtitleLabel.label(
                sub.originalName,
                sub.nameSuffix,
                sub.languageCode,
            )
            subtitleRows += OptionRow(
                PlayerOptionKeys.subtitleKey(sub),
                labelOr(rawLabel, "Subtitle ${index + 1}"),
                null,
                sub,
                true,
                sub == selectedSub,
            )
        }
        val subtitleOptions = ArrayList<PlayerOption>()
        val newSubtitleTargets = HashMap<Long, SubtitleData?>()
        var selectedSubtitleId: Long? = null
        for ((id, row) in planOptions(subtitleRows, subtitleIds)) {
            subtitleOptions += PlayerOption(id, row.label, row.reason)
            newSubtitleTargets[id] = row.target
            if (row.selected) selectedSubtitleId = id
        }
        subtitleTargets.clear()
        subtitleTargets.putAll(newSubtitleTargets)
        return BuiltGroup(subtitleOptions, selectedSubtitleId)
    }

    private fun buildAudioOptions(
        audioList: List<AudioTrack>,
        currentAudio: AudioTrack?,
    ): BuiltGroup {
        fun isSelectedAudio(track: AudioTrack): Boolean {
            val cur = currentAudio ?: return false
            return if (track.id != null || cur.id != null) {
                track.id == cur.id && track.formatIndex == cur.formatIndex
            } else {
                track.language == cur.language && track.label == cur.label
            }
        }
        val selectedAudio = audioList.firstOrNull(::isSelectedAudio)
        val audioLabels = PlayerAudioLabel.labelsFor(audioList)
        val audioRows = boundedWithSelected(
            audioList,
            PlayerRemoteLimits.MAX_AUDIO_OPTIONS,
            selectedAudio,
        ).map { entry ->
            val index = entry.index
            val track = audioList[index]
            val label = labelOr(audioLabels.getOrNull(index), PlayerAudioLabel.DEFAULT_AUDIO)
            val selected = track == selectedAudio
            val disabled = !selected && track.id == null && track.language == null
            OptionRow(
                PlayerOptionKeys.audioKey(track),
                label,
                if (disabled) "Not selectable" else null,
                AudioChoice(track.language, track.id, track.formatIndex),
                !disabled,
                selected,
            )
        }
        val audioOptions = ArrayList<PlayerOption>()
        val newAudioTargets = HashMap<Long, AudioChoice>()
        var selectedAudioId: Long? = null
        for ((id, row) in planOptions(audioRows, audioIds)) {
            audioOptions += PlayerOption(id, row.label, row.reason)
            if (row.executable) row.target?.let { newAudioTargets[id] = it }
            if (row.selected) selectedAudioId = id
        }
        audioTargets.clear()
        audioTargets.putAll(newAudioTargets)
        return BuiltGroup(audioOptions, selectedAudioId)
    }

    private fun buildQualityOptions(
        allVideos: List<VideoTrack>,
        qualityState: PlayerQualityTruth.State,
        autoReason: String?,
    ): BuiltGroup {
        val videoList = allVideos.sortedBy { it.height?.times(-1) ?: 0 }
        val autoSelected = qualityState == PlayerQualityTruth.State.Auto
        val unknownQuality = qualityState == PlayerQualityTruth.State.Unknown
        val manualTrackId = (qualityState as? PlayerQualityTruth.State.Manual)?.trackId
        val selectedVideo = manualTrackId?.let { id -> videoList.firstOrNull { it.id == id } }
        val qualityRows = ArrayList<OptionRow<QualityChoice>>()
        qualityRows += OptionRow(
            "q|auto",
            "Auto",
            autoReason,
            QualityChoice.Auto,
            autoReason == null,
            autoSelected,
        )
        val qualityMax = (PlayerRemoteLimits.MAX_QUALITY_OPTIONS - 1).coerceAtLeast(0)
        for (entry in boundedWithSelected(videoList, qualityMax, selectedVideo)) {
            val index = entry.index
            val track = videoList[index]
            val label = labelOr(
                track.label ?: if (track.width != null && track.height != null) {
                    "${track.width}x${track.height}"
                } else null,
                "Quality ${index + 1}",
            )
            val selected = manualTrackId != null && track.id == manualTrackId
            val disabled = unknownQuality || track.id == null
            val reason = when {
                unknownQuality && !selected -> "Unknown selection"
                track.id == null && !selected -> "Not selectable"
                else -> null
            }
            qualityRows += OptionRow(
                PlayerOptionKeys.qualityKey(track),
                label,
                reason,
                QualityChoice.Track(track),
                !disabled,
                selected,
            )
        }
        val qualityOptions = ArrayList<PlayerOption>()
        val newQualityTargets = HashMap<Long, QualityChoice>()
        var selectedQualityId: Long? = null
        for ((id, row) in planOptions(qualityRows, qualityIds)) {
            qualityOptions += PlayerOption(id, row.label, row.reason)
            if (row.executable) row.target?.let { newQualityTargets[id] = it }
            if (row.selected) selectedQualityId = id
        }
        qualityTargets.clear()
        qualityTargets.putAll(newQualityTargets)
        return BuiltGroup(qualityOptions, selectedQualityId)
    }

    override fun attachArtworkListener(listener: (() -> Unit)?) {
        artworkListener = listener
    }

    override fun attachVolumeMonitor(onChanged: () -> Unit) {
        if (volumeMonitor != null) return
        val appContext = try {
            fragment?.context?.applicationContext
        } catch (_: Throwable) {
            null
        } ?: return
        try {
            val monitor = TvAudioVolumeMonitor(appContext, onChanged)
            monitor.start()
            volumeMonitor = monitor
        } catch (_: Throwable) {
            volumeMonitor = null
        }
    }

    override fun detachVolumeMonitor() {
        val monitor = volumeMonitor
        volumeMonitor = null
        try {
            monitor?.close()
        } catch (_: Throwable) {
        }
    }

    override fun executePlayerVolumeCommand(command: PlayerVolumeCommand): Boolean {
        val monitor = volumeMonitor ?: return false
        return monitor.setVolume(command.level)
    }

    override fun executePlayerOptionCommand(command: PlayerOptionCommand): Boolean {
        val f = fragment ?: return false
        return when (command.group) {
            PlayerOptionGroup.source -> {
                val link = sourceTargets[command.optionId] ?: return false
                switchSourcePreservingPlayback(f, link)
                true
            }
            PlayerOptionGroup.subtitles -> {
                if (!subtitleTargets.containsKey(command.optionId)) return false
                selectSubtitleWithReload(f, subtitleTargets[command.optionId])
            }
            PlayerOptionGroup.audio -> {
                val choice = audioTargets[command.optionId] ?: return false
                f.player.setPreferredAudioTrack(choice.language, choice.id, choice.formatIndex)
                true
            }
            PlayerOptionGroup.quality -> {
                val choice = qualityTargets[command.optionId] ?: return false
                when (choice) {
                    QualityChoice.Auto -> {
                        val parameters = f.playerView?.player?.trackSelectionParameters
                        if (parameters != null && !PlayerQualityTruth.hasVideoOverride(parameters)) {
                            return true
                        }
                        reloadPreservingPlayback(f)
                    }
                    is QualityChoice.Track -> {
                        val track = choice.track
                        val trackId = track.id ?: return false
                        if (f.player.getVideoTracks().allVideoTracks.none { it.id == trackId }) {
                            return false
                        }
                        f.player.setMaxVideoSize(
                            track.width ?: Int.MAX_VALUE,
                            track.height ?: Int.MAX_VALUE,
                            trackId,
                        )
                        true
                    }
                }
            }
        }
    }

    private fun switchSourcePreservingPlayback(f: GeneratorPlayer, link: VideoLink) {
        val wasPlaying = isActuallyPlaying(f)
        PlayerSourceSwitch(
            readPlaying = { wasPlaying },
            load = { f.remoteLoadLink(link) },
            play = { playAfterSourceLoad(f) },
            pause = { pauseAfterSourceLoad(f) },
        ).switchSource()
    }

    private fun isActuallyPlaying(f: GeneratorPlayer): Boolean = try {
        val media = f.playerView?.player
        if (media != null) {
            media.isPlaying ||
                (media.playbackState == Player.STATE_BUFFERING && media.playWhenReady)
        } else {
            f.player.getIsPlaying()
        }
    } catch (_: Throwable) {
        false
    }

    private fun playAfterSourceLoad(f: GeneratorPlayer) {
        try {
            // Restore play on the newly-created player in the same main action.
            f.player.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
        } catch (_: Throwable) {
        }
    }

    private fun pauseAfterSourceLoad(f: GeneratorPlayer) {
        try {
            // Restore pause on the newly-created player in the same main action.
            f.player.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
        } catch (_: Throwable) {
        }
    }

    private fun selectSubtitleWithReload(f: GeneratorPlayer, subtitle: SubtitleData?): Boolean {
        val player = f.player
        val wasPlaying = wasPlaying(f)
        val needsReload = try {
            f.remoteSelectSubtitle(subtitle)
        } catch (_: Throwable) {
            return false
        }
        if (!needsReload) return true
        val ctx = f.context ?: return false
        return try {
            player.saveData()
            player.reloadPlayer(ctx)
            if (wasPlaying) {
                player.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
            } else {
                player.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Reloads the current source to truly clear a video-track override; keeps pause/play+position. */
    private fun reloadPreservingPlayback(f: GeneratorPlayer): Boolean {
        val player = f.player
        val ctx = f.context ?: return false
        val wasPlaying = wasPlaying(f)
        return try {
            player.saveData()
            player.reloadPlayer(ctx)
            if (wasPlaying) {
                player.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
            } else {
                player.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun wasPlaying(f: GeneratorPlayer): Boolean = try {
        f.playerView?.player?.isPlaying ?: f.player.getIsPlaying()
    } catch (_: Throwable) {
        false
    }

    override fun executePlayerCommand(command: PlayerCommand): Boolean {
        val f = fragment ?: return false
        val player = f.player
        return when (command.action) {
            PlayerAction.play -> {
                player.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
                true
            }
            PlayerAction.pause -> {
                player.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
                true
            }
            PlayerAction.seekTo -> {
                val requested = command.arg ?: return false
                val duration = clampMedia(positionOf { player.getDuration() })
                val target = PlayerRemoteSeek.clamp(requested, duration) ?: return false
                player.seekTo(target, PlayerEventSource.Sync)
                true
            }
        }
    }

    private fun positionOf(read: () -> Long?): Long = try {
        read() ?: 0L
    } catch (_: Throwable) {
        0L
    }

    private fun clampMedia(value: Long): Long =
        value.coerceIn(0L, PlayerRemoteLimits.MAX_POSITION_MS)

    private fun artworkFor(metaKey: String): String? {
        val launch = synchronized(artworkLock) {
            if (artworkKey != metaKey) {
                artworkKey = metaKey
                artworkValue = null
                requestedArtworkKey = null
            }
            val cached = artworkValue
            if (cached != null || requestedArtworkKey == metaKey) return cached
            val metadata = posterMetadata()
            val url = metadata?.url?.takeIf { it.isNotBlank() } ?: return null
            val context = fragment?.context?.applicationContext ?: return null
            requestedArtworkKey = metaKey
            Triple(url, metadata.headers, context)
        }
        val (url, headers, context) = launch
        try {
            PlayerArtworkExecutor.executor.execute {
                if (synchronized(artworkLock) { artworkKey != metaKey }) return@execute
                val bitmap = try {
                    context.getImageBitmapFromUrl(url, headers)
                } catch (_: Throwable) {
                    null
                } ?: return@execute
                val encoded = encodeThumbnail(bitmap) ?: return@execute
                val notify: (() -> Unit)? = synchronized(artworkLock) {
                    if (artworkKey == metaKey) {
                        artworkValue = encoded
                        artworkListener
                    } else {
                        null
                    }
                }
                try {
                    notify?.invoke()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            synchronized(artworkLock) {
                if (requestedArtworkKey == metaKey) requestedArtworkKey = null
            }
        }
        return null
    }

    private fun encodeThumbnail(source: Bitmap): String? {
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return null
        val scale = minOf(96f / width.toFloat(), 144f / height.toFloat(), 1f)
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val scaled = if (targetWidth == width && targetHeight == height) {
            source
        } else {
            Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
        }
        try {
            for (quality in intArrayOf(55, 40, 25)) {
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) continue
                val bytes = out.toByteArray()
                if (bytes.isEmpty() || bytes.size > PlayerRemoteLimits.MAX_ARTWORK_IMAGE_BYTES) continue
                val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                if (encoded.length <= PlayerRemoteLimits.MAX_ARTWORK_BASE64_CHARS &&
                    encoded.startsWith("/9j/")
                ) {
                    return encoded
                }
            }
        } finally {
            if (scaled !== source) scaled.recycle()
        }
        return null
    }

    private var volumeMonitor: TvAudioVolumeMonitor? = null
    private val artworkLock = Any()
    private var artworkKey: String? = null
    private var artworkValue: String? = null
    private var requestedArtworkKey: String? = null

    private var optionGen: String? = null
    private var sourceCacheKey: SourceCacheKey? = null
    private var sourceBuilt: BuiltGroup? = null
    private var subtitleCacheKey: SubtitleCacheKey? = null
    private var subtitleBuilt: BuiltGroup? = null
    private var audioCacheKey: AudioCacheKey? = null
    private var audioBuilt: BuiltGroup? = null
    private var qualityCacheKey: QualityCacheKey? = null
    private var qualityBuilt: BuiltGroup? = null
    private val optionRandom = Random()
    private val usedOptionIds = LinkedHashSet<Long>()
    private val retiredOptionIds = LinkedHashSet<Long>()
    private val sourceIds = LinkedHashMap<String, Long>()
    private val subtitleIds = LinkedHashMap<String, Long>()
    private val audioIds = LinkedHashMap<String, Long>()
    private val qualityIds = LinkedHashMap<String, Long>()
    private val sourceTargets = HashMap<Long, VideoLink>()
    private val subtitleTargets = HashMap<Long, SubtitleData?>()
    private val audioTargets = HashMap<Long, AudioChoice>()
    private val qualityTargets = HashMap<Long, QualityChoice>()
    @Volatile
    private var artworkListener: (() -> Unit)? = null

    companion object {
        private const val MAX_TRACKED_OPTION_IDS = 1024
        private val forcedInitialLinks: MutableMap<VideoGenerator<*>, VideoLink> =
            Collections.synchronizedMap(WeakHashMap<VideoGenerator<*>, VideoLink>())

        /** Arms [link] for exactly the next initial selection of [generator]. */
        fun forceInitialLink(generator: VideoGenerator<*>, link: VideoLink) {
            forcedInitialLinks[generator] = link
        }

        /** Clears an unused forced link, e.g. when launch fails before the player consumes it. */
        fun clearForcedInitialLink(generator: VideoGenerator<*>?) {
            if (generator != null) {
                forcedInitialLinks.remove(generator)
            }
        }

        /** Consumes the forced link once; null when no handoff link is armed. */
        fun takeForcedInitialLink(generator: VideoGenerator<*>?): VideoLink? {
            if (generator == null) return null
            return forcedInitialLinks.remove(generator)
        }
    }
}
