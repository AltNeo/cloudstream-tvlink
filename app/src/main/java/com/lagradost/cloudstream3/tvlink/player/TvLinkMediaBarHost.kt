package com.lagradost.cloudstream3.tvlink.player

import android.graphics.BitmapFactory
import android.util.Base64
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream3.tvlink.TvLink
import java.util.Locale
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Shared player-bar/sheet words and pure UI calculations. */
internal object PlayerMediaText {
    const val PLAYING_PREFIX = "Playing on"
    const val PAUSED_PREFIX = "Paused on"
    const val RECONNECTING_PREFIX = "Reconnecting to"
    const val NOT_RESPONDING = "TV didn't respond"
    const val BUFFERING = "TV is buffering…"
    const val FALLBACK_TITLE = "TV playback"
    const val PLAY = "Play"
    const val PAUSE = "Pause"
    const val OPEN_REMOTE = "Open TV remote"
    const val CLOSE_REMOTE = "Close TV remote"
    const val SEEK_BACK_10 = "-10 s"
    const val SEEK_FORWARD_10 = "+10 s"
    const val SLIDER_LABEL = "Seek on TV"
    const val VOLUME = "Volume"
    const val VOLUME_SLIDER_LABEL = "TV volume"
    const val USE_TV_REMOTE_VOLUME = "Use the TV remote for volume"
    const val SOURCE = "Source"
    const val SUBTITLES = "Subtitles"
    const val AUDIO = "Audio"
    const val QUALITY = "Quality"
    const val NO_OPTIONS = "No options available"

    fun status(view: PlayerRemoteView): String {
        val tv = view.tvName.ifBlank { "TV" }
        return when {
            view.reconnecting -> "$RECONNECTING_PREFIX $tv..."
            view.failed -> NOT_RESPONDING
            view.buffering -> BUFFERING
            view.playing -> "$PLAYING_PREFIX $tv"
            else -> "$PAUSED_PREFIX $tv"
        }
    }

    fun progressFraction(view: PlayerRemoteView): Float {
        if (view.durationMs <= 0L) return 0f
        return (view.positionMs.toDouble() / view.durationMs.toDouble())
            .coerceIn(0.0, 1.0)
            .toFloat()
    }

    fun canPlayPause(view: PlayerRemoteView): Boolean =
        view.visible && view.active && view.canPlayPause && !view.reconnecting && !view.pending

    fun canSeek(view: PlayerRemoteView): Boolean =
        view.visible && view.active && view.canSeek && view.durationMs > 0L &&
            !view.reconnecting && !view.pending

    fun canSelectOption(view: PlayerRemoteView, option: PlayerOption): Boolean =
        view.visible && view.active && !view.reconnecting && !view.pending &&
            option.disabledReason == null

    fun canSetVolume(view: PlayerRemoteView): Boolean =
        view.visible && view.active && !view.reconnecting && !view.pending &&
            view.volume != null

    fun volumeSteps(volume: PlayerVolume): Int {
        val range = volume.max - volume.min
        return if (range in 2..30) range - 1 else 0
    }

    fun volumeTargetFromSlider(volume: PlayerVolume, sliderValue: Float): Int? {
        if (!sliderValue.isFinite()) return null
        return sliderValue.roundToInt().coerceIn(volume.min, volume.max)
    }

    fun optionLabel(option: PlayerOption, selected: Boolean): String =
        if (selected) "✓ ${option.label}" else option.label

    fun seekTargetBy(view: PlayerRemoteView, deltaMs: Long): Long? {
        val max = when {
            view.durationMs > 0L -> view.durationMs.coerceAtMost(PlayerRemoteLimits.MAX_POSITION_MS)
            else -> PlayerRemoteLimits.MAX_POSITION_MS
        }
        return (view.positionMs + deltaMs).coerceIn(0L, max)
    }

    fun seekTargetFromSlider(view: PlayerRemoteView, sliderMs: Long): Long? =
        PlayerRemoteSeek.clamp(sliderMs, view.durationMs)

    fun formatTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1_000L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}

/** Decode bounded inline JPEG artwork off main; invalid/oversized data falls back to null. */
private fun decodeArtwork(base64: String?): ImageBitmap? {
    if (base64 == null) return null
    if (base64.length > PlayerRemoteLimits.MAX_ARTWORK_BASE64_CHARS || base64.length % 4 != 0) return null
    if (!base64.startsWith("/9j/")) return null
    val bytes = try {
        Base64.decode(base64, Base64.DEFAULT)
    } catch (_: Throwable) {
        return null
    }
    if (bytes.isEmpty() || bytes.size > PlayerRemoteLimits.MAX_ARTWORK_IMAGE_BYTES) return null
    if (bytes.size < 3 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte() || bytes[2] != 0xFF.toByte()) {
        return null
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    } catch (_: Throwable) {
        return null
    }
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return null
    if (width > PlayerRemoteLimits.MAX_ARTWORK_DIMENSION_PX ||
        height > PlayerRemoteLimits.MAX_ARTWORK_DIMENSION_PX ||
        width.toLong() * height.toLong() > PlayerRemoteLimits.MAX_ARTWORK_PIXELS
    ) {
        return null
    }
    if (bounds.outMimeType?.lowercase(Locale.ROOT) != "image/jpeg") return null
    val bitmap = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Throwable) {
        null
    } ?: return null
    if (bitmap.width > PlayerRemoteLimits.MAX_ARTWORK_DIMENSION_PX ||
        bitmap.height > PlayerRemoteLimits.MAX_ARTWORK_DIMENSION_PX ||
        bitmap.width.toLong() * bitmap.height.toLong() > PlayerRemoteLimits.MAX_ARTWORK_PIXELS
    ) {
        bitmap.recycle()
        return null
    }
    return try {
        bitmap.asImageBitmap()
    } catch (_: Throwable) {
        bitmap.recycle()
        null
    }
}

@Composable
private fun PosterThumb(artwork: ImageBitmap?, modifier: Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (artwork != null) {
            Image(
                bitmap = artwork,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = "TV",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/** Media bar: poster/placeholder, title/episode, status, play/pause, progress; tap opens sheet. */
@Composable
internal fun TvLinkMediaBar(
    view: PlayerRemoteView,
    artwork: ImageBitmap?,
    onTogglePlayPause: () -> Unit,
    onOpenRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!view.visible) return
    val status = PlayerMediaText.status(view)
    val title = view.title ?: PlayerMediaText.FALLBACK_TITLE
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = PlayerMediaText.OPEN_REMOTE, onClick = onOpenRemote),
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 4.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PosterThumb(artwork = artwork, modifier = Modifier.size(44.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val episodeLabel = view.episodeLabel
                    if (!episodeLabel.isNullOrBlank()) {
                        Text(
                            text = episodeLabel,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = status,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (view.canPlayPause) {
                    val toggleLabel = if (view.playing) PlayerMediaText.PAUSE else PlayerMediaText.PLAY
                    val pendingToggle = view.pendingAction == PlayerAction.play ||
                        view.pendingAction == PlayerAction.pause
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        IconButton(
                            onClick = onTogglePlayPause,
                            enabled = PlayerMediaText.canPlayPause(view),
                            modifier = Modifier
                                .size(48.dp)
                                .semantics { contentDescription = toggleLabel },
                        ) {
                            if (pendingToggle) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text(
                                    text = if (view.playing) "❚❚" else "▶",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        }
                    }
                }
            }
            LinearProgressIndicator(
                progress = { PlayerMediaText.progressFraction(view) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface,
            )
        }
    }
}

/** Bottom sheet remote: poster, status, seek slider, ±10 s and play/pause. */
@Composable
internal fun TvLinkPlayerSheet(
    view: PlayerRemoteView,
    artwork: ImageBitmap?,
    onDismiss: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onSetVolume: (Int) -> Unit,
    onSelectOption: (PlayerOptionGroup, Long) -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler(onBack = onDismiss)
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClick = onDismiss),
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .safeDrawingPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PosterThumb(artwork = artwork, modifier = Modifier.size(width = 72.dp, height = 96.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = view.title ?: PlayerMediaText.FALLBACK_TITLE,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val episodeLabel = view.episodeLabel
                            if (!episodeLabel.isNullOrBlank()) {
                                Text(
                                    text = episodeLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = PlayerMediaText.status(view),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(48.dp)
                                .semantics { contentDescription = PlayerMediaText.CLOSE_REMOTE },
                        ) {
                            Text(text = "✕", style = MaterialTheme.typography.titleMedium)
                        }
                    }

                    val seekEnabled = PlayerMediaText.canSeek(view)
                    if (view.durationMs > 0L) {
                        var dragValue by remember(view.playerGen) { mutableStateOf<Float?>(null) }
                        val maxValue = view.durationMs.toFloat().coerceAtLeast(1f)
                        val sliderValue = (dragValue ?: view.positionMs.toFloat()).coerceIn(0f, maxValue)
                        Slider(
                            value = sliderValue,
                            onValueChange = { dragValue = it },
                            onValueChangeFinished = {
                                val target = PlayerMediaText.seekTargetFromSlider(
                                    view,
                                    (dragValue ?: view.positionMs).toLong(),
                                )
                                dragValue = null
                                if (target != null) onSeekTo(target)
                            },
                            enabled = seekEnabled,
                            valueRange = 0f..maxValue,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = PlayerMediaText.SLIDER_LABEL },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = PlayerMediaText.formatTime((dragValue ?: view.positionMs).toLong()),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = PlayerMediaText.formatTime(view.durationMs),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                            OutlinedButton(
                                onClick = { onSeekBy(-10_000L) },
                                enabled = seekEnabled,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp),
                            ) { Text(PlayerMediaText.SEEK_BACK_10) }
                            Button(
                                onClick = onTogglePlayPause,
                                enabled = PlayerMediaText.canPlayPause(view),
                                modifier = Modifier
                                    .weight(1.3f)
                                    .heightIn(min = 56.dp),
                            ) {
                                val pendingToggle = view.pendingAction == PlayerAction.play ||
                                    view.pendingAction == PlayerAction.pause
                                if (pendingToggle) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Text(if (view.playing) PlayerMediaText.PAUSE else PlayerMediaText.PLAY)
                                }
                            }
                            OutlinedButton(
                                onClick = { onSeekBy(10_000L) },
                                enabled = seekEnabled,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp),
                            ) { Text(PlayerMediaText.SEEK_FORWARD_10) }
                        }
                    }

                    VolumeSection(
                        view = view,
                        onSetVolume = onSetVolume,
                    )

                    OptionGroupSection(
                        title = PlayerMediaText.SOURCE,
                        group = PlayerOptionGroup.source,
                        view = view,
                        onSelectOption = onSelectOption,
                    )
                    OptionGroupSection(
                        title = PlayerMediaText.SUBTITLES,
                        group = PlayerOptionGroup.subtitles,
                        view = view,
                        onSelectOption = onSelectOption,
                    )
                    OptionGroupSection(
                        title = PlayerMediaText.AUDIO,
                        group = PlayerOptionGroup.audio,
                        view = view,
                        onSelectOption = onSelectOption,
                    )
                    OptionGroupSection(
                        title = PlayerMediaText.QUALITY,
                        group = PlayerOptionGroup.quality,
                        view = view,
                        onSelectOption = onSelectOption,
                    )
                }
            }
        }
    }
}

@Composable
private fun VolumeSection(
    view: PlayerRemoteView,
    onSetVolume: (Int) -> Unit,
) {
    val volume = view.volume
    if (volume == null) {
        Text(
            text = PlayerMediaText.USE_TV_REMOTE_VOLUME,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val enabled = PlayerMediaText.canSetVolume(view)
    var dragValue by remember(view.playerGen, volume.min, volume.max) { mutableStateOf<Float?>(null) }
    val pendingVolume = view.pendingVolumeLevel != null
    val sliderValue = (dragValue ?: volume.level.toFloat())
        .coerceIn(volume.min.toFloat(), volume.max.toFloat())
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = PlayerMediaText.VOLUME, style = MaterialTheme.typography.titleSmall)
            if (pendingVolume) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            }
            Text(
                text = "${volume.level}/${volume.max}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = sliderValue,
            onValueChange = { if (enabled) dragValue = it },
            onValueChangeFinished = {
                val target = PlayerMediaText.volumeTargetFromSlider(
                    volume,
                    dragValue ?: volume.level.toFloat(),
                )
                dragValue = null
                if (target != null && target != volume.level) onSetVolume(target)
            },
            enabled = enabled,
            valueRange = volume.min.toFloat()..volume.max.toFloat(),
            steps = PlayerMediaText.volumeSteps(volume),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { contentDescription = PlayerMediaText.VOLUME_SLIDER_LABEL },
        )
    }
}

@Composable
private fun OptionGroupSection(
    title: String,
    group: PlayerOptionGroup,
    view: PlayerRemoteView,
    onSelectOption: (PlayerOptionGroup, Long) -> Unit,
) {
    val options = view.optionsFor(group)
    val selectedId = view.selectedOptionId(group)
    val groupPending = view.pendingOptionGroup == group
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            if (groupPending) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            }
        }
        if (options.isEmpty()) {
            Text(
                text = PlayerMediaText.NO_OPTIONS,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                options.forEach { option ->
                    val selected = option.id == selectedId
                    val pendingThis = groupPending && view.pendingOptionId == option.id
                    OutlinedButton(
                        onClick = { onSelectOption(group, option.id) },
                        enabled = PlayerMediaText.canSelectOption(view, option),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(max = 220.dp),
                        border = BorderStroke(
                            if (selected) 2.dp else 1.dp,
                            if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                        ),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (pendingThis) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                            }
                            Column {
                                Text(
                                    text = PlayerMediaText.optionLabel(option, selected),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                option.disabledReason?.let { reason ->
                                    Text(
                                        text = reason,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Injects exactly one lifecycle-owned ComposeView into the upstream holder above bottom nav and
 * removes it on destroy. The bar/sheet hide while an active Chromecast session owns playback.
 */
internal object TvLinkMediaBarHost {
    private val mounted = WeakHashMap<ComponentActivity, ComposeView>()

    fun attach(activity: ComponentActivity) {
        if (mounted.containsKey(activity)) return
        val view = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CloudStreamThemeAppSettings {
                    val lifecycle = activity.lifecycle
                    var lifecycleStarted by remember(activity) {
                        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    }
                    DisposableEffect(activity) {
                        val observer = LifecycleEventObserver { _, _ ->
                            lifecycleStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        }
                        lifecycle.addObserver(observer)
                        onDispose { lifecycle.removeObserver(observer) }
                    }
                    var playerView by remember(activity) { mutableStateOf(TvLink.phonePlayerState.value) }
                    LaunchedEffect(activity, lifecycleStarted) {
                        if (!lifecycleStarted) return@LaunchedEffect
                        // StateFlow immediately replays the newest snapshot when resumed/started.
                        TvLink.phonePlayerState.collect { playerView = it }
                    }
                    var castActive by remember(activity) { mutableStateOf(castIsActive(activity)) }
                    var sheetOpen by rememberSaveable { mutableStateOf(false) }
                    val artwork by produceState<ImageBitmap?>(initialValue = null, playerView.artworkBase64) {
                        value = withContext(Dispatchers.Default) {
                            decodeArtwork(playerView.artworkBase64)
                        }
                    }
                    LaunchedEffect(activity, lifecycleStarted) {
                        if (!lifecycleStarted) return@LaunchedEffect
                        while (true) {
                            castActive = castIsActive(activity)
                            delay(500L)
                        }
                    }
                    LaunchedEffect(playerView.visible, castActive) {
                        if (!playerView.visible || castActive) sheetOpen = false
                    }
                    if (!castActive) {
                        TvLinkMediaBar(
                            view = playerView,
                            artwork = artwork,
                            onTogglePlayPause = {
                                val action = if (playerView.playing) PlayerAction.pause else PlayerAction.play
                                TvLink.sendPhonePlayerAction(action)
                            },
                            onOpenRemote = { sheetOpen = true },
                        )
                        if (sheetOpen && playerView.visible) {
                            TvLinkPlayerSheet(
                                view = playerView,
                                artwork = artwork,
                                onDismiss = { sheetOpen = false },
                                onTogglePlayPause = {
                                    val action = if (playerView.playing) PlayerAction.pause else PlayerAction.play
                                    TvLink.sendPhonePlayerAction(action)
                                },
                                onSeekTo = { target ->
                                    TvLink.sendPhonePlayerAction(PlayerAction.seekTo, target)
                                },
                                onSeekBy = { delta ->
                                    PlayerMediaText.seekTargetBy(playerView, delta)?.let { target ->
                                        TvLink.sendPhonePlayerAction(PlayerAction.seekTo, target)
                                    }
                                },
                                onSetVolume = { level ->
                                    TvLink.sendPhonePlayerVolume(level)
                                },
                                onSelectOption = { group, optionId ->
                                    TvLink.sendPhonePlayerOption(group, optionId)
                                },
                            )
                        }
                    }
                }
            }
        }
        mounted[activity] = view
        activity.lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_START -> ensureMounted(activity)
                    Lifecycle.Event.ON_DESTROY -> {
                        detach(activity)
                        source.lifecycle.removeObserver(this)
                    }
                    else -> Unit
                }
            }
        })
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ensureMounted(activity)
        }
    }

    private fun ensureMounted(activity: ComponentActivity) {
        val view = mounted[activity] ?: return
        if (view.parent != null) return
        val holder = activity.findViewById<ViewGroup?>(R.id.cast_mini_controller_holder) ?: return
        if (holder is LinearLayout) holder.orientation = LinearLayout.VERTICAL
        holder.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun detach(activity: ComponentActivity) {
        val view = mounted.remove(activity) ?: return
        view.disposeComposition()
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun castIsActive(activity: ComponentActivity): Boolean {
        return try {
            val session = (activity as? MainActivity)?.mSessionManager?.currentCastSession
            session?.remoteMediaClient?.currentItem != null
        } catch (_: Throwable) {
            false
        }
    }
}
