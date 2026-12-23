package com.lagradost.cloudstream3.tvlink

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import qrcode.QRCode

@Composable
fun TvLinkPairingScreen(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            when (state.role) {
                TvLinkUiRole.TV -> TvPairingContent(state, dispatch)
                TvLinkUiRole.PHONE -> PhonePairingContent(state, dispatch)
            }
        }
    }
}

/** A button with a clearly visible DPAD focus ring. */
@Composable
private fun FocusButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    outlined: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val ring = Modifier.border(
        BorderStroke(if (focused) 3.dp else 0.dp, MaterialTheme.colorScheme.primary),
        MaterialTheme.shapes.extraLarge,
    )
    val base = modifier
        .onFocusChanged { focused = it.isFocused }
        .then(ring)
    if (outlined) {
        OutlinedButton(onClick = onClick, modifier = base, enabled = enabled) { Text(text) }
    } else {
        Button(onClick = onClick, modifier = base, enabled = enabled) { Text(text) }
    }
}

@Composable
private fun TvPairingContent(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val controls = tvLinkControls(state).associate { it.id to it.enabled }
    val enabled = controls["pair-phone"] == true
    // Re-focus the primary button when the QR is replaced by the success state.
    LaunchedEffect(state.pairedPhoneName) {
        runCatching { focusRequester.requestFocus() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = "TV Link", style = MaterialTheme.typography.headlineMedium)
        StatusText(state)
        FocusButton(
            text = when {
                state.qr != null -> "Show new QR"
                state.pairedPhoneName != null -> "Pair another phone"
                else -> "Pair a phone"
            },
            onClick = { dispatch(TvLinkUiEvent.IssueQr) },
            modifier = Modifier.focusRequester(focusRequester),
            enabled = enabled,
        )
        if (state.peers.isNotEmpty()) {
            Text("Paired phones", style = MaterialTheme.typography.titleMedium)
            state.peers.forEach { peer ->
                Text(peer.name.ifBlank { "Phone" }, style = MaterialTheme.typography.bodyLarge)
            }
        }
        val qr = state.qr
        if (qr != null) {
            Text(
                "Open CloudStream on your phone, then Settings > TV Link, and scan this code. " +
                    "If the camera cannot scan it, show the pairing link below and enter it on the phone.",
                style = MaterialTheme.typography.bodyLarge,
            )
            val bitmap = remember(qr.value) {
                runCatching {
                    QRCode.ofRoundedSquares()
                        .build(qr.value)
                        .render()
                        .nativeImage() as Bitmap
                }.getOrNull()
            }
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Pairing QR code",
                    modifier = Modifier.size(260.dp),
                )
            } else {
                Text("Could not draw the QR code. Try Show new QR.", color = MaterialTheme.colorScheme.error)
            }
            FocusButton(
                text = if (state.showInviteText) "Hide pairing link" else "Show pairing link",
                onClick = { dispatch(TvLinkUiEvent.ToggleInviteText) },
                enabled = controls["show-link"] == true,
                outlined = true,
            )
            if (state.showInviteText) {
                Text(
                    "Only share this single-use link with your phone. Select and copy it, or type it " +
                        "on the phone's TV Link screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                SelectionContainer {
                    Text(
                        text = qr.value,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Text("Single use. Expires after five minutes or when you leave this screen.")
        }
    }
}

@Composable
private fun PhonePairingContent(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    var uriText by remember { mutableStateOf("") }
    var addressText by remember { mutableStateOf("") }
    val controls = tvLinkControls(state).associate { it.id to it.enabled }
    fun submitUri() {
        val value = uriText
        uriText = "" // the invite is single use; do not keep it in UI state
        dispatch(TvLinkUiEvent.SubmitPairUri(value))
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text = "TV Link", style = MaterialTheme.typography.headlineMedium)
        StatusText(state)

        Text("Saved TVs", style = MaterialTheme.typography.titleMedium)
        if (state.peers.isEmpty()) {
            Text("No saved TV")
        }
        state.peers.forEach { peer ->
            Text(peer.name.ifBlank { "TV" }, style = MaterialTheme.typography.titleSmall)
            Text(tvLinkPeerStatusText(state, peer), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton(
                    text = "Reconnect",
                    onClick = { dispatch(TvLinkUiEvent.ReconnectSaved(peer.id)) },
                    enabled = controls["reconnect:${peer.id}"] == true,
                )
                FocusButton(
                    text = "Forget",
                    onClick = { dispatch(TvLinkUiEvent.ForgetPeer(peer.id)) },
                    enabled = controls["forget:${peer.id}"] == true,
                    outlined = true,
                )
            }
        }

        Text("Pair a TV", style = MaterialTheme.typography.titleMedium)
        Text("On the TV open Settings > TV Link > Pair a phone, then paste the pairing link.")
        OutlinedTextField(
            value = uriText,
            onValueChange = { uriText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Pairing link") },
            placeholder = { Text("Paste the pairing link from the TV") },
            enabled = controls["pair-uri"] == true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submitUri() }),
        )
        FocusButton(
            text = "Pair with TV",
            onClick = { submitUri() },
            enabled = controls["pair-tv"] == true,
        )

        if (controls.containsKey("address")) {
            val name = state.peers.firstOrNull { it.id == state.pairedPeerId }?.name?.ifBlank { null } ?: "saved TV"
            Text("Connect by address", style = MaterialTheme.typography.titleMedium)
            Text("Use if the TV is not found automatically. Only works for $name.")
            OutlinedTextField(
                value = addressText,
                onValueChange = { addressText = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("TV address") },
                placeholder = { Text("192.0.2.3 or [2001:db8::1]:46910") },
                enabled = controls["address"] == true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { dispatch(TvLinkUiEvent.ConnectManual(addressText)) }),
            )
            FocusButton(
                text = "Connect",
                onClick = { dispatch(TvLinkUiEvent.ConnectManual(addressText)) },
                enabled = controls["connect-address"] == true,
            )
        }
    }
}

@Composable
private fun StatusText(state: TvLinkUiState) {
    Text(
        text = tvLinkStatusText(state),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (state.status == TvLinkUiStatus.ERROR) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}
