package com.lagradost.cloudstream3.tvlink

import android.graphics.Bitmap
import android.util.Base64
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteText
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.tvlink.player.PlayerArtwork
import com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource
import com.lagradost.cloudstream3.tvlink.player.playerGenerationKey
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getImageBitmapFromUrl
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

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
        val playing = try {
            f.playerView?.player?.isPlaying ?: player.getIsPlaying()
        } catch (_: Throwable) {
            false
        }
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
            capabilities = listOf("playPause", "seek"),
            artworkBase64 = artworkFor(artworkKey),
        ).normalized()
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
            artworkExecutor.execute {
                if (synchronized(artworkLock) { artworkKey != metaKey }) return@execute
                val bitmap = try {
                    context.getImageBitmapFromUrl(url, headers)
                } catch (_: Throwable) {
                    null
                } ?: return@execute
                val encoded = encodeThumbnail(bitmap) ?: return@execute
                synchronized(artworkLock) {
                    if (artworkKey == metaKey) artworkValue = encoded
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

    private val artworkLock = Any()
    private var artworkKey: String? = null
    private var artworkValue: String? = null
    private var requestedArtworkKey: String? = null
    private val artworkExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-poster").apply { isDaemon = true }
    }

    companion object {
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
