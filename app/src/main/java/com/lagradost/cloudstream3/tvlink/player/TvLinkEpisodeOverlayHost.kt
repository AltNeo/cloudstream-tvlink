package com.lagradost.cloudstream3.tvlink.player

import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import kotlinx.coroutines.flow.StateFlow
import java.util.WeakHashMap

/** TV-side countdown/finding/notice overlay owned by TVLink; no upstream layout edits. */
internal object TvLinkEpisodeOverlayHost {
    private val mounted = WeakHashMap<ComponentActivity, ComposeView>()
    private val observers = WeakHashMap<ComponentActivity, LifecycleEventObserver>()

    fun attach(
        activity: ComponentActivity,
        ui: StateFlow<EpisodeNavUi>,
        onPlayNow: () -> Unit,
        onCancel: () -> Unit,
    ) {
        if (mounted.containsKey(activity)) return
        val view = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                CloudStreamThemeAppSettings {
                    val state by ui.collectAsState()
                    TvLinkEpisodeOverlay(state, onPlayNow, onCancel)
                }
            }
        }
        mounted[activity] = view
        fun ensureMounted() {
            if (view.parent != null) return
            val root = activity.findViewById<ViewGroup?>(android.R.id.content) ?: return
            root.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> ensureMounted()
                Lifecycle.Event.ON_DESTROY -> detach(activity)
                else -> Unit
            }
        }
        observers[activity] = observer
        activity.lifecycle.addObserver(observer)
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) ensureMounted()
    }

    fun detach(activity: ComponentActivity) {
        observers.remove(activity)?.let { observer ->
            try { activity.lifecycle.removeObserver(observer) } catch (_: Throwable) {}
        }
        val view = mounted.remove(activity) ?: return
        try { view.disposeComposition() } catch (_: Throwable) {}
        (view.parent as? ViewGroup)?.removeView(view)
    }
}

@Composable
private fun TvLinkEpisodeOverlay(
    state: EpisodeNavUi,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
) {
    val countdown = state.countdownSeconds
    val notice = state.episodeNotice
    val finding = state.findingTitle
    if (countdown == null && notice == null && finding == null) return
    val focus = remember { FocusRequester() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(16.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp,
            modifier = Modifier.widthIn(max = 560.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val text = when {
                    notice != null -> notice
                    finding != null -> finding
                    countdown != null -> {
                        val title = state.nextTitle?.takeIf { it.isNotBlank() } ?: "next episode"
                        "Next: $title in $countdown"
                    }
                    else -> ""
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (countdown != null && notice == null && finding == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    ) {
                        OutlinedButton(onClick = onCancel) { Text("Cancel") }
                        Button(
                            onClick = onPlayNow,
                            modifier = Modifier.focusRequester(focus),
                        ) { Text("Play now") }
                    }
                    LaunchedEffect(Unit) {
                        try { focus.requestFocus() } catch (_: Throwable) {}
                    }
                }
            }
        }
    }
}
