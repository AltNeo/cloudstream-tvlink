package com.lagradost.cloudstream3.tvlink

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.tvlink.handoff.HandoffText
import com.lagradost.cloudstream3.tvlink.handoff.HandoffUiState
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.tvTargetLabel

/** One status line the card shows. Pure so the exact words are unit-testable. */
internal data class HandoffCardText(val lines: List<String>, val canPlayHere: Boolean)

internal fun handoffCardText(
    status: TvHandoffStatus,
    connecting: String? = null,
    retryable: Boolean = false,
    mediaBarShowsPlayback: Boolean = false,
): HandoffCardText? =
    if (connecting != null) HandoffCardText(listOf(HandoffText.connecting(connecting)), false)
    else when (status) {
    TvHandoffStatus.Idle -> null
    is TvHandoffStatus.Sending -> HandoffCardText(
        listOf(HandoffText.sending(status.tvName)), false,
    )
    is TvHandoffStatus.Playing -> if (mediaBarShowsPlayback) null else HandoffCardText(
        listOf(HandoffText.playing(status.tvName)), false,
    )
    is TvHandoffStatus.CantPlay -> HandoffCardText(
        listOf(HandoffText.headline(status.tvName), HandoffText.reason(status.failure, status.detail)),
        status.canPlayHere,
    )
    TvHandoffStatus.Declined -> HandoffCardText(listOf(BindingConsentText.DECLINED), false)
}

/** No TV Link card over a local player; only a failure for a send started from there may show. */
internal fun handoffOverlayVisible(state: HandoffUiState, localPlayerOpen: Boolean): Boolean {
    if (!state.visible) return false
    if (!localPlayerOpen) return true
    return state.startedInLocalPlayer &&
        state.picker == null &&
        state.status is TvHandoffStatus.CantPlay
}

/**
 * Computes extra bottom padding so the card sits above the full phone bar (including the
 * countdown row), never over it. [barTopPx] is the media bar's measured top in window pixels.
 */
internal object HandoffCardPlacement {
    fun extraBottomPaddingPx(
        hostBottomPx: Int,
        barTopPx: Int?,
        safeBottomPx: Int,
        basePaddingPx: Int,
        gapPx: Int,
    ): Int {
        if (barTopPx == null || hostBottomPx <= barTopPx) return 0
        return (hostBottomPx - barTopPx + gapPx - safeBottomPx - basePaddingPx).coerceAtLeast(0)
    }
}

/**
 * Nonblocking status and picker for the phone. Place it at the bottom of a host Box; it covers
 * only its own card, so the screen underneath stays usable. Back and Dismiss both call [onClear].
 * Nothing here approves a profile: consent is the backend's separate prompt.
 */
@Composable
internal fun TvLinkHandoffOverlay(
    state: HandoffUiState,
    onChoose: (peerId: String) -> Unit,
    onPlayHere: () -> Unit,
    onClear: () -> Unit,
    onRetry: () -> Unit = {},
    mediaBarShowsPlayback: Boolean = false,
    localPlayerOpen: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (!handoffOverlayVisible(state, localPlayerOpen)) return
    val picker = state.picker
    val card = if (picker == null) {
        handoffCardText(state.status, state.connecting, state.retryable, mediaBarShowsPlayback)
    } else null
    if (picker == null && card == null && state.notice == null) return
    BackHandler(onBack = onClear)
    Box(modifier = modifier.safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.notice?.let { notice ->
                    Text(notice, style = MaterialTheme.typography.bodyMedium)
                }
                if (picker != null) {
                    Text(HandoffText.PICKER_TITLE, style = MaterialTheme.typography.titleMedium)
                    picker.rows.forEach { row ->
                        Button(
                            onClick = { onChoose(row.peerId) },
                            enabled = row.paired,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(tvTargetLabel(row))
                        }
                    }
                    OutlinedButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
                        Text(BindingConsentText.CANCEL)
                    }
                } else {
                    if (card != null) {
                        Column(
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            card.lines.forEachIndexed { i, line ->
                                Text(
                                    line,
                                    style = if (i == 0) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state.retryable) {
                                Button(onClick = onRetry) { Text("Retry") }
                            }
                            if (card.canPlayHere) {
                                Button(onClick = onPlayHere) { Text(HandoffText.PLAY_HERE) }
                            }
                            OutlinedButton(onClick = onClear) { Text(HandoffText.DISMISS) }
                        }
                    }
                }
            }
        }
    }
}
