package com.lagradost.cloudstream3.tvlink.player

import android.graphics.BitmapFactory
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.fragment.NavHostFragment
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteSeek
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream3.tvlink.TvLink
import com.lagradost.cloudstream3.tvlink.TvLinkLocalPlayer
import com.lagradost.cloudstream3.tvlink.clearActivityFocusAndKeyboard
import com.lagradost.cloudstream3.tvlink.findUnderlyingActivity
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
    const val MORE = "More"
    const val CLOSE = "Close"
    const val PREVIOUS = "Previous"
    const val NEXT = "Next"
    const val PLAY_NOW = "Play now"
    const val CANCEL = "Cancel"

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

    fun canEpisodeAction(view: PlayerRemoteView): Boolean =
        view.visible && view.active && !view.reconnecting && !view.pending

    fun episodeNavLine(view: PlayerRemoteView): String? = when {
        view.pendingEpisodeAction == PlayerEpisodeAction.cancel -> null
        !view.episodeNotice.isNullOrBlank() -> view.episodeNotice
        !view.findingTitle.isNullOrBlank() -> view.findingTitle
        view.countdownSeconds != null -> {
            val title = view.nextTitle?.takeIf { it.isNotBlank() } ?: "next episode"
            "Next: $title in ${view.countdownSeconds}"
        }
        else -> null
    }

    /** Countdown actions disappear at once once Cancel/Play now is in flight. */
    fun showCountdownRow(view: PlayerRemoteView): Boolean =
        view.countdownSeconds != null && view.episodeNotice == null && view.findingTitle == null &&
            view.pendingEpisodeAction != PlayerEpisodeAction.cancel &&
            view.pendingEpisodeAction != PlayerEpisodeAction.playNow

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

/** Pure visibility gates for the phone bar; local player and TV hosts never show it. */
internal object TvLinkBarVisibility {
    fun showOnResultPage(
        isPhoneRole: Boolean,
        destinationId: Int?,
        resultPhoneDestinationId: Int,
        playerActive: Boolean,
        castActive: Boolean,
        localPlayerOpen: Boolean = false,
    ): Boolean = isPhoneRole &&
        destinationId == resultPhoneDestinationId &&
        playerActive &&
        !castActive &&
        !localPlayerOpen

    fun showInHolder(
        isPhoneRole: Boolean,
        destinationId: Int?,
        hiddenDestinationIds: Set<Int>,
        playerActive: Boolean,
        castActive: Boolean,
        localPlayerOpen: Boolean = false,
    ): Boolean = isPhoneRole &&
        destinationId != null &&
        destinationId !in hiddenDestinationIds &&
        playerActive &&
        !castActive &&
        !localPlayerOpen

    /** The result overlay is below the hidden bottom nav; the holder sits above the nav only when visible. */
    fun needsBottomInset(restrictToResultPage: Boolean, bottomNavVisible: Boolean): Boolean =
        restrictToResultPage || !bottomNavVisible
}

internal data class PhoneBarLayoutState(
    val owner: WeakReference<ComponentActivity>? = null,
    val token: Any? = null,
    val visible: Boolean = false,
    val topInWindowPx: Int = 0,
) {
    override fun toString(): String =
        "PhoneBarLayoutState(visible=$visible, hasTop=${topInWindowPx > 0})"
}

/** Shares the measured phone bar top with the handoff overlay so cards sit above the full bar. */
internal object TvLinkPhoneBarLayout {
    private val mutable = MutableStateFlow(PhoneBarLayoutState())
    val state: StateFlow<PhoneBarLayoutState> = mutable

    fun update(activity: ComponentActivity, token: Any, topInWindowPx: Int) {
        mutable.value = PhoneBarLayoutState(WeakReference(activity), token, visible = true, topInWindowPx = topInWindowPx)
    }

    fun clear(token: Any) {
        if (mutable.value.token === token) mutable.value = PhoneBarLayoutState()
    }

    internal fun resetForTest() {
        mutable.value = PhoneBarLayoutState()
    }
}

private val holderHiddenDestinations = setOf(
    R.id.navigation_results_phone,
    R.id.navigation_results_tv,
    R.id.navigation_player,
)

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
    onEpisodeAction: (PlayerEpisodeAction) -> Unit,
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
                    PlayerMediaText.episodeNavLine(view)?.let { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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
            if (PlayerMediaText.showCountdownRow(view)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        OutlinedButton(
                            onClick = { onEpisodeAction(PlayerEpisodeAction.cancel) },
                            enabled = PlayerMediaText.canEpisodeAction(view),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(PlayerMediaText.CANCEL, maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = { onEpisodeAction(PlayerEpisodeAction.playNow) },
                            enabled = PlayerMediaText.canEpisodeAction(view),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(PlayerMediaText.PLAY_NOW, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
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
    onEpisodeAction: (PlayerEpisodeAction) -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val activity = remember(context) { context.findUnderlyingActivity() }
    val dismiss: () -> Unit = {
        focus.clearFocus(force = true)
        keyboard?.hide()
        clearActivityFocusAndKeyboard(activity)
        onDismiss()
    }
    DisposableEffect(activity) {
        clearActivityFocusAndKeyboard(activity)
        onDispose { clearActivityFocusAndKeyboard(activity) }
    }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler(onBack = dismiss)
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClick = dismiss),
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
                            onClick = dismiss,
                            modifier = Modifier
                                .size(48.dp)
                                .semantics { contentDescription = PlayerMediaText.CLOSE_REMOTE },
                        ) {
                            Text(text = "✕", style = MaterialTheme.typography.titleMedium)
                        }
                    }

                    OutlinedButton(
                        onClick = { com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteHost.open(view.tvName) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Open remote (D-pad and typing)") }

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
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = PlayerMediaText.SEEK_BACK_10,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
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
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = PlayerMediaText.SEEK_FORWARD_10,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }

                    EpisodeActionSection(
                        view = view,
                        onEpisodeAction = onEpisodeAction,
                    )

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
private fun EpisodeActionSection(
    view: PlayerRemoteView,
    onEpisodeAction: (PlayerEpisodeAction) -> Unit,
) {
    val enabled = PlayerMediaText.canEpisodeAction(view)
    val line = PlayerMediaText.episodeNavLine(view)
    if (!view.hasPrev && !view.hasNext && line == null) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        line?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (view.episodeNotice != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (PlayerMediaText.showCountdownRow(view)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(
                    onClick = { onEpisodeAction(PlayerEpisodeAction.cancel) },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(PlayerMediaText.CANCEL) }
                Button(
                    onClick = { onEpisodeAction(PlayerEpisodeAction.playNow) },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(PlayerMediaText.PLAY_NOW) }
            }
        }
        if (view.hasPrev || view.hasNext) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (view.hasPrev) {
                    OutlinedButton(
                        onClick = { onEpisodeAction(PlayerEpisodeAction.previous) },
                        enabled = enabled && view.pendingEpisodeAction == null,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(PlayerMediaText.PREVIOUS) }
                }
                if (view.hasNext) {
                    OutlinedButton(
                        onClick = { onEpisodeAction(PlayerEpisodeAction.next) },
                        enabled = enabled && view.pendingEpisodeAction == null,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(PlayerMediaText.NEXT) }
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
    if (group == PlayerOptionGroup.subtitles) {
        SubtitleOptionSection(title, view, onSelectOption)
        return
    }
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

@Composable
private fun SubtitleOptionSection(
    title: String,
    view: PlayerRemoteView,
    onSelectOption: (PlayerOptionGroup, Long) -> Unit,
) {
    val preferredTags = remember { PlayerSubtitleOrder.phonePreferredSubtitleTags() }
    val ordered = remember(view.subtitleOptions, view.selectedSubtitleId, preferredTags) {
        PlayerSubtitleOrder.orderOptions(
            view.subtitleOptions,
            view.selectedSubtitleId,
            preferredTags,
        )
    }
    val groupPending = view.pendingOptionGroup == PlayerOptionGroup.subtitles
    var showAll by rememberSaveable(view.playerGen) { mutableStateOf(false) }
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
        if (ordered.isEmpty()) {
            Text(
                text = PlayerMediaText.NO_OPTIONS,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlayerSubtitleOrder.inlineOptions(ordered).forEach { option ->
                        SubtitleOptionButton(
                            option = option,
                            selected = option.id == view.selectedSubtitleId,
                            pending = groupPending && view.pendingOptionId == option.id,
                            enabled = PlayerMediaText.canSelectOption(view, option),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .widthIn(max = 220.dp),
                            onClick = { onSelectOption(PlayerOptionGroup.subtitles, option.id) },
                        )
                    }
                }
                if (PlayerSubtitleOrder.showsMore(ordered)) {
                    OutlinedButton(
                        onClick = { showAll = true },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(max = 220.dp),
                    ) {
                        Text(
                            text = PlayerMediaText.MORE,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
    if (showAll && ordered.isNotEmpty()) {
        SubtitleAllDialog(
            title = title,
            options = ordered,
            view = view,
            onSelectOption = { optionId ->
                showAll = false
                onSelectOption(PlayerOptionGroup.subtitles, optionId)
            },
            onDismiss = { showAll = false },
        )
    }
}

@Composable
private fun SubtitleOptionButton(
    option: PlayerOption,
    selected: Boolean,
    pending: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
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
            if (pending) {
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

@Composable
private fun SubtitleAllDialog(
    title: String,
    options: List<PlayerOption>,
    view: PlayerRemoteView,
    onSelectOption: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.7f).coerceAtLeast(220f).dp
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(PlayerMediaText.CLOSE)
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val groupPending = view.pendingOptionGroup == PlayerOptionGroup.subtitles
                    options.forEach { option ->
                        SubtitleOptionButton(
                            option = option,
                            selected = option.id == view.selectedSubtitleId,
                            pending = groupPending && view.pendingOptionId == option.id,
                            enabled = PlayerMediaText.canSelectOption(view, option),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            onClick = { onSelectOption(option.id) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Injects the lifecycle-owned phone bar into the upstream holder above bottom nav, and a second
 * TVLink-owned overlay at the bottom of the phone result page while a TV player is active. The
 * result overlay is paired with TVLink-owned bottom padding on the result content so it covers no
 * buttons (including Bookmark and Download). Local player and TV hosts never show either bar.
 */
internal object TvLinkMediaBarHost {
    private data class ResultPaddingState(
        val holder: View,
        val originalBottom: Int,
        val appliedBottom: Int,
    )

    private val mounted = WeakHashMap<ComponentActivity, ComposeView>()
    private val resultViews = WeakHashMap<ComponentActivity, ComposeView>()
    private val resultPaddings = WeakHashMap<ComponentActivity, ResultPaddingState>()

    fun attach(activity: ComponentActivity) {
        if (mounted.containsKey(activity)) return
        val view = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CloudStreamThemeAppSettings {
                    PhoneBarContent(activity)
                }
            }
        }
        val resultView = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CloudStreamThemeAppSettings {
                    PhoneBarContent(
                        activity = activity,
                        restrictToResultPage = true,
                        onBarHeightChanged = { height ->
                            updateResultPadding(activity, height)
                        },
                    )
                }
            }
        }
        mounted[activity] = view
        resultViews[activity] = resultView
        activity.lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        ensureMounted(activity)
                        ensureResultMounted(activity)
                    }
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
            ensureResultMounted(activity)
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

    private fun ensureResultMounted(activity: ComponentActivity) {
        val view = resultViews[activity] ?: return
        if (view.parent != null) return
        val root = activity.findViewById<ViewGroup?>(R.id.homeRoot) ?: return
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
    }

    private fun detach(activity: ComponentActivity) {
        updateResultPadding(activity, 0)
        resultPaddings.remove(activity)
        mounted.remove(activity)?.let { view ->
            view.disposeComposition()
            (view.parent as? ViewGroup)?.removeView(view)
        }
        resultViews.remove(activity)?.let { view ->
            view.disposeComposition()
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    private fun updateResultPadding(activity: ComponentActivity, heightPx: Int) {
        val current = activity.findViewById<View?>(R.id.result_main_holder)
        val previous = resultPaddings[activity]
        if (previous != null && previous.holder !== current) {
            restorePadding(previous)
            resultPaddings.remove(activity)
        }
        val existing = resultPaddings[activity]
        if (heightPx <= 0 || current == null) {
            existing?.let {
                restorePadding(it)
                resultPaddings.remove(activity)
            }
            return
        }
        val originalBottom = existing?.originalBottom ?: current.paddingBottom
        val targetBottom = originalBottom + heightPx
        if (existing != null &&
            existing.holder === current &&
            existing.appliedBottom == targetBottom &&
            current.paddingBottom == targetBottom
        ) {
            return
        }
        current.setPadding(
            current.paddingLeft,
            current.paddingTop,
            current.paddingRight,
            targetBottom,
        )
        resultPaddings[activity] = ResultPaddingState(current, originalBottom, targetBottom)
    }

    private fun restorePadding(state: ResultPaddingState) {
        state.holder.setPadding(
            state.holder.paddingLeft,
            state.holder.paddingTop,
            state.holder.paddingRight,
            state.originalBottom,
        )
    }
}

@Composable
private fun PhoneBarContent(
    activity: ComponentActivity,
    restrictToResultPage: Boolean = false,
    onBarHeightChanged: ((Int) -> Unit)? = null,
) {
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
    val localPlayerOpen by TvLinkLocalPlayer.open.collectAsState()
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
    var destinationId by remember(activity) { mutableStateOf(currentDestinationId(activity)) }
    var bottomNavVisible by remember(activity) {
        mutableStateOf(activity.findViewById<View?>(R.id.nav_view)?.visibility == View.VISIBLE)
    }
    LaunchedEffect(activity, lifecycleStarted) {
        if (!lifecycleStarted) return@LaunchedEffect
        while (true) {
            destinationId = currentDestinationId(activity)
            bottomNavVisible = activity.findViewById<View?>(R.id.nav_view)?.visibility == View.VISIBLE
            delay(150L)
        }
    }
    val showBar = if (restrictToResultPage) {
        TvLinkBarVisibility.showOnResultPage(
            isPhoneRole = true,
            destinationId = destinationId,
            resultPhoneDestinationId = R.id.navigation_results_phone,
            playerActive = playerView.visible,
            castActive = castActive,
            localPlayerOpen = localPlayerOpen,
        )
    } else {
        TvLinkBarVisibility.showInHolder(
            isPhoneRole = true,
            destinationId = destinationId,
            hiddenDestinationIds = holderHiddenDestinations,
            playerActive = playerView.visible,
            castActive = castActive,
            localPlayerOpen = localPlayerOpen,
        )
    }
    LaunchedEffect(playerView.visible, castActive, showBar, restrictToResultPage, localPlayerOpen) {
        if (!playerView.visible || castActive || localPlayerOpen || (restrictToResultPage && !showBar)) {
            sheetOpen = false
        }
    }
    var barHeightPx by remember { mutableStateOf(0) }
    if (restrictToResultPage) {
        DisposableEffect(showBar) {
            if (!showBar) onBarHeightChanged?.invoke(0)
            onDispose {
                if (showBar) onBarHeightChanged?.invoke(0)
            }
        }
        val currentShowBar by rememberUpdatedState(showBar)
        val currentBarHeight by rememberUpdatedState(barHeightPx)
        val syncPadding by rememberUpdatedState(onBarHeightChanged)
        LaunchedEffect(activity, lifecycleStarted) {
            if (!lifecycleStarted) return@LaunchedEffect
            while (true) {
                syncPadding?.invoke(if (currentShowBar) currentBarHeight else 0)
                delay(200L)
            }
        }
    }
    val barLayoutToken = remember(activity) { Any() }
    DisposableEffect(activity, showBar) {
        if (!showBar) TvLinkPhoneBarLayout.clear(barLayoutToken)
        onDispose { TvLinkPhoneBarLayout.clear(barLayoutToken) }
    }
    val barContent: @Composable () -> Unit = {
        TvLinkMediaBar(
            view = playerView,
            artwork = artwork,
            modifier = Modifier.onGloballyPositioned { coordinates ->
                TvLinkPhoneBarLayout.update(
                    activity = activity,
                    token = barLayoutToken,
                    topInWindowPx = coordinates.positionInWindow().y.roundToInt(),
                )
            },
            onTogglePlayPause = {
                val action = if (playerView.playing) PlayerAction.pause else PlayerAction.play
                TvLink.sendPhonePlayerAction(action)
            },
            onEpisodeAction = { action -> TvLink.sendPhonePlayerEpisode(action) },
            onOpenRemote = { sheetOpen = true },
        )
    }
    if (showBar && !localPlayerOpen) {
        if (restrictToResultPage) {
            // nav_view is hidden on navigation_results_phone; the fragment root applies the
            // system-bar bottom inset, so this overlay and result_main_holder padding share the
            // same bottom edge above the system navigation bar.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { size ->
                            barHeightPx = size.height
                            onBarHeightChanged?.invoke(size.height)
                        },
                ) {
                    barContent()
                }
            }
        } else {
            val needInset = TvLinkBarVisibility.needsBottomInset(
                restrictToResultPage = false,
                bottomNavVisible = bottomNavVisible,
            )
            Box(modifier = if (needInset) Modifier.navigationBarsPadding() else Modifier) {
                barContent()
            }
        }
    }
    if (sheetOpen && !localPlayerOpen && playerView.visible && (!restrictToResultPage || showBar)) {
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
            onEpisodeAction = { action -> TvLink.sendPhonePlayerEpisode(action) },
        )
    }
}

private fun castIsActive(activity: ComponentActivity): Boolean {
    return try {
        val session = (activity as? MainActivity)?.mSessionManager?.currentCastSession
        session?.remoteMediaClient?.currentItem != null
    } catch (_: Throwable) {
        false
    }
}

private fun currentDestinationId(activity: ComponentActivity): Int? {
    return try {
        val navHost = (activity as? FragmentActivity)
            ?.supportFragmentManager
            ?.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
        navHost?.navController?.currentDestination?.id
    } catch (_: Throwable) {
        null
    }
}
