package com.lagradost.cloudstream3.tvlink

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Uses the host theme, so TV Link matches the rest of the app. */
@Composable
fun TvLinkPairingScreen(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) =
    TvLinkPairingScreen(state, dispatch, GmsTvLinkQrScanner)

@Composable
internal fun TvLinkPairingScreen(
    state: TvLinkUiState,
    dispatch: (TvLinkUiEvent) -> Unit,
    scanner: TvLinkQrScanner,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (state.role) {
            TvLinkUiRole.TV -> TvPairingContent(state, dispatch)
            TvLinkUiRole.PHONE -> PhonePairingContent(state, dispatch, scanner)
        }
    }
}

/** The ring is the button's own border, so it follows its shape with no gap and is absent unfocused. */
@Composable
private fun FocusButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    outlined: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ring = BorderStroke(3.dp, MaterialTheme.colorScheme.onBackground)
    val sized = modifier.heightIn(min = 48.dp)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        if (outlined) {
            OutlinedButton(
                onClick = onClick,
                modifier = sized,
                enabled = enabled,
                interactionSource = interaction,
                border = if (focused) ring else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) { Text(text) }
        } else {
            Button(
                onClick = onClick,
                modifier = sized,
                enabled = enabled,
                interactionSource = interaction,
                border = if (focused) ring else null,
            ) { Text(text) }
        }
    }
}

@Composable
private fun TvPairingContent(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val enabled = tvLinkControls(state).first { it.id == "pair-phone" }.enabled
    // Focus the primary button first, and again when the QR is replaced by the success state.
    LaunchedEffect(state.pairedPhoneName) {
        runCatching { focusRequester.requestFocus() }
    }
    // TV-safe margins; two columns that always fit 960x540dp without scrolling.
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 48.dp, vertical = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(1f)
                .background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            val density = LocalDensity.current
            val availablePx = with(density) { minOf(maxWidth, maxHeight).roundToPx() }
            val qr = state.qr
            val bitmap = if (qr != null) {
                remember(qr.value, availablePx) { TvLinkQr.bitmap(qr.value, availablePx) }
            } else {
                null
            }
            if (bitmap != null) {
                // 1:1 pixels at a whole-module scale: no resampling, so module widths stay even.
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Pairing QR code",
                    modifier = Modifier.size(with(density) { bitmap.width.toDp() }),
                    contentScale = ContentScale.None,
                    filterQuality = FilterQuality.None,
                )
            } else {
                Text(
                    when {
                        qr != null -> "Could not draw the QR code."
                        state.status == TvLinkUiStatus.CONNECTING -> "Creating QR code..."
                        else -> "QR code appears here"
                    },
                    color = Color.Black,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Text("Pair a phone", style = MaterialTheme.typography.headlineMedium)
            Text("1. On your phone, open CloudStream > Settings > TV Link.", style = MaterialTheme.typography.bodyLarge)
            Text("2. Tap Scan QR code.", style = MaterialTheme.typography.bodyLarge)
            Text("3. Point the camera at this screen.", style = MaterialTheme.typography.bodyLarge)
            StatusText(state)
            FocusButton(
                text = when {
                    state.qr != null -> "New QR code"
                    state.pairedPhoneName != null -> "Pair another phone"
                    else -> "Show QR code"
                },
                onClick = { dispatch(TvLinkUiEvent.IssueQr) },
                modifier = Modifier.focusRequester(focusRequester),
                enabled = enabled,
            )
            val tvControls = tvLinkControls(state).associate { it.id to it.enabled }
            val phones = tvLinkPairedNames(state.peers)
            if (phones.isNotEmpty()) {
                Text("Paired phones", style = MaterialTheme.typography.titleMedium)
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.peers.forEachIndexed { index, peer ->
                        Row(
                            modifier = Modifier.fillMaxWidth().focusable(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    phones[index],
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.semantics {
                                        liveRegion = LiveRegionMode.Polite
                                    },
                                )
                                Text(
                                    tvLinkPhoneReadiness(state, peer),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val syncPref = com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSettings
                            var syncEnabled by remember(peer.id) { mutableStateOf(syncPref.isEnabled(peer.id)) }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("Sync Continue Watching", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = syncEnabled,
                                    onCheckedChange = { enabled ->
                                        syncEnabled = enabled
                                        syncPref.setEnabled(peer.id, enabled)
                                        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onSettingChanged(peer.id)
                                    },
                                )
                            }
                            FocusButton(
                                text = "Forget",
                                onClick = { dispatch(TvLinkUiEvent.RequestForget(peer.id)) },
                                enabled = tvControls["forget:${peer.id}"] == true,
                                outlined = true,
                            )
                        }
                    }
                }
            }
            val confirm = state.forgetConfirmPeerId
            val confirmPeer = confirm?.let { id -> state.peers.firstOrNull { it.id == id } }
            if (confirm != null && confirmPeer != null) {
                val safeName = safePhoneName(confirmPeer.name)
                AlertDialog(
                    onDismissRequest = { dispatch(TvLinkUiEvent.CancelForget) },
                    title = { Text("Forget phone?") },
                    text = {
                        Text(
                            "Forget $safeName? This removes this phone's trust, live connection and profile approval. Other paired phones stay connected.",
                        )
                    },
                    confirmButton = {
                        LaunchedEffect(confirmFocus) { runCatching { confirmFocus.requestFocus() } }
                        FocusButton(
                            text = "Forget",
                            onClick = { dispatch(TvLinkUiEvent.ConfirmForget(confirm)) },
                            modifier = Modifier.focusRequester(confirmFocus),
                            enabled = tvControls["confirm-forget:$confirm"] == true,
                        )
                    },
                    dismissButton = {
                        FocusButton(
                            text = BindingConsentText.CANCEL,
                            onClick = { dispatch(TvLinkUiEvent.CancelForget) },
                            enabled = tvControls["cancel-forget"] == true,
                            outlined = true,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun PhonePairingContent(
    state: TvLinkUiState,
    dispatch: (TvLinkUiEvent) -> Unit,
    scanner: TvLinkQrScanner,
) {
    val context = LocalContext.current
    var uriText by remember { mutableStateOf("") }
    var addressText by remember { mutableStateOf("") }
    var pasteOpen by remember { mutableStateOf(false) }
    var remoteFor by remember { mutableStateOf<String?>(null) }
    state.peers.firstOrNull { it.id == remoteFor }?.let { peer ->
        com.lagradost.cloudstream3.tvlink.remote.TvLinkRemoteDialog(
            tvName = peer.name,
            onDismiss = { remoteFor = null },
        )
    }
    val controls = tvLinkControls(state, pasteOpen, uriText).associate { it.id to it.enabled }
    fun submitUri() {
        if (uriText.isBlank()) return // nothing to pair; never report an error for an empty field
        val value = uriText
        uriText = "" // the invite is single use; do not keep it in UI state
        dispatch(TvLinkUiEvent.SubmitPairUri(value))
    }
    fun scan() {
        scanner.scan(context) { result ->
            when (result) {
                is TvLinkScanResult.Value -> dispatch(TvLinkUiEvent.SubmitPairUri(result.text))
                TvLinkScanResult.Cancelled -> Unit
                TvLinkScanResult.Downloading -> dispatch(TvLinkUiEvent.ScanUnavailable(downloading = true))
                TvLinkScanResult.Unavailable -> dispatch(TvLinkUiEvent.ScanUnavailable(downloading = false))
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = "TV Link", style = MaterialTheme.typography.headlineMedium)
        StatusText(state)

        Text(
            "On the TV open Settings > TV Link and choose Show QR code, then scan it here.",
            style = MaterialTheme.typography.bodyMedium,
        )
        FocusButton(
            text = "Scan QR code",
            onClick = { scan() },
            modifier = Modifier.fillMaxWidth(),
            enabled = controls["scan-qr"] == true,
        )

        if (state.peers.isNotEmpty()) {
            Text("Saved TVs", style = MaterialTheme.typography.titleMedium)
        }
        state.peers.forEach { peer ->
            Text(peer.name.ifBlank { "TV" }, style = MaterialTheme.typography.titleSmall)
            Text(tvLinkPeerStatusText(state, peer), style = MaterialTheme.typography.bodyMedium)
            val syncPref = com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSettings
            var syncEnabled by remember(peer.id) { mutableStateOf(syncPref.isEnabled(peer.id)) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Sync Continue Watching", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = syncEnabled,
                    onCheckedChange = { enabled ->
                        syncEnabled = enabled
                        syncPref.setEnabled(peer.id, enabled)
                        com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressRuntime.onSettingChanged(peer.id)
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton(
                    text = "Reconnect",
                    onClick = { dispatch(TvLinkUiEvent.ReconnectSaved(peer.id)) },
                    enabled = controls["reconnect:${peer.id}"] == true,
                )
                FocusButton(
                    text = "Remote",
                    onClick = { remoteFor = peer.id },
                    enabled = state.livePeerId == peer.id && state.liveStatus == TvLinkPhoneStatus.READY,
                    outlined = true,
                )
                FocusButton(
                    text = "Forget",
                    onClick = { dispatch(TvLinkUiEvent.ForgetPeer(peer.id)) },
                    enabled = controls["forget:${peer.id}"] == true,
                    outlined = true,
                )
            }
        }

        TextButton(onClick = { pasteOpen = !pasteOpen }) {
            Text(if (pasteOpen) "Hide link entry" else "Can't scan?")
        }
        if (pasteOpen) {
            Text("Paste the pairing link from the TV.", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = uriText,
                onValueChange = { uriText = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Pairing link") },
                enabled = controls["pair-uri"] == true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitUri() }),
            )
            FocusButton(
                text = "Pair with link",
                onClick = { submitUri() },
                enabled = controls["pair-link"] == true,
            )
        }

        if (controls.containsKey("address")) {
            val name = state.peers.firstOrNull { it.id == state.pairedPeerId }?.name?.ifBlank { null } ?: "saved TV"
            Text("Connect by address", style = MaterialTheme.typography.titleMedium)
            Text("Use if the TV is not found automatically. Only works for $name.", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = addressText,
                onValueChange = { addressText = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("TV address") },
                placeholder = { Text("192.0.2.3 or [2001:db8::1]:46910") },
                enabled = controls["address"] == true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (addressText.isNotBlank()) dispatch(TvLinkUiEvent.ConnectManual(addressText))
                }),
            )
            FocusButton(
                text = "Connect",
                onClick = { dispatch(TvLinkUiEvent.ConnectManual(addressText)) },
                enabled = controls["connect-address"] == true && addressText.isNotBlank(),
            )
        }
    }
}

@Composable
private fun StatusText(state: TvLinkUiState) {
    Text(
        text = tvLinkStatusText(state),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyLarge,
        color = if (state.status == TvLinkUiStatus.ERROR) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}
