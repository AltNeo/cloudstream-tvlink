package com.lagradost.cloudstream3.tvlink

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.asImageBitmap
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

@Composable
private fun TvPairingContent(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "TV Link",
            style = MaterialTheme.typography.headlineSmall,
        )
        StatusText(state)
        Button(
            onClick = { dispatch(TvLinkUiEvent.IssueQr) },
            modifier = Modifier.focusRequester(focusRequester),
        ) {
            Text(if (state.qr == null) "Pair a phone" else "Show new QR")
        }
        val qr = state.qr
        if (qr != null) {
            Text("Scan this QR with CloudStream on your phone.")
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
                    modifier = Modifier.size(240.dp),
                )
            }
            Text("Single use. Expires after five minutes.")
        }
    }
}

@Composable
private fun PhonePairingContent(state: TvLinkUiState, dispatch: (TvLinkUiEvent) -> Unit) {
    var uriText by remember { mutableStateOf("") }
    var addressText by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Pair a TV",
            style = MaterialTheme.typography.headlineSmall,
        )
        StatusText(state)
        Text("Pairing URI", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = uriText,
            onValueChange = { uriText = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = false,
            placeholder = { Text("Paste the pairing URI from the TV") },
        )
        Button(
            onClick = { dispatch(TvLinkUiEvent.SubmitPairUri(uriText)) },
            modifier = Modifier.focusRequester(focusRequester),
        ) {
            Text("Pair with TV")
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = if (state.pairedPeerId == null) "No saved TV" else "Saved TV: ${state.pairedPeerId}",
            style = MaterialTheme.typography.titleMedium,
        )
        Text("TV address", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = addressText,
            onValueChange = { addressText = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("192.0.2.3 or [2001:db8::1]:46910") },
        )
        Button(
            onClick = { dispatch(TvLinkUiEvent.ConnectManual(addressText)) },
        ) {
            Text(if (state.pairedPeerId == null) "Connect" else "Reconnect")
        }
    }
}

@Composable
private fun StatusText(state: TvLinkUiState) {
    val status = when (state.status) {
        TvLinkUiStatus.IDLE -> if (state.role == TvLinkUiRole.TV) "Not showing a QR" else "Not paired"
        TvLinkUiStatus.CONNECTING -> when {
            state.pending == TvLinkUiPending.RECONNECT -> "Reconnecting..."
            state.role == TvLinkUiRole.TV -> "Waiting for phone..."
            else -> "Pairing..."
        }
        TvLinkUiStatus.READY -> "Ready"
        TvLinkUiStatus.ERROR -> state.error ?: "Pairing failed"
    }
    Text(
        text = status,
        color = if (state.status == TvLinkUiStatus.ERROR) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}
