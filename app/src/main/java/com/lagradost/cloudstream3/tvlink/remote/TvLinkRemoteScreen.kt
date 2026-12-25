package com.lagradost.cloudstream3.tvlink.remote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.tvlink.TvLink
import com.lagradost.cloudstream3.tvlink.clearActivityFocusAndKeyboard
import com.lagradost.cloudstream3.tvlink.findUnderlyingActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** User-facing strings and pure status logic for the remote screen. */
internal object RemoteScreenText {
    const val TITLE = "TV remote"
    const val CLOSE = "Close remote"
    const val NEEDS_UPDATE = "Update CloudStream on the TV to use the remote"
    const val OPEN_APP = "Open CloudStream on the TV"
    const val READY = "Ready"
    const val WAITING = "Waiting for the TV"
    const val LINK_LOST_GRACE_MS = 8_000L

    /**
     * [tvHeardRecently]: the TV sent any TV Link message in the last 10 s, so silence is not "old version".
     * [waitedForLink]: 8 s elapsed without a link; the TV app may be in the background.
     */
    fun status(
        state: PhoneRemoteState,
        waitedForStatus: Boolean,
        tvHeardRecently: Boolean = false,
        waitedForLink: Boolean = waitedForStatus,
    ): String = when {
        !state.linked -> if (waitedForLink) OPEN_APP else WAITING
        !state.supported -> when {
            !waitedForStatus -> "Connecting to the remote..."
            tvHeardRecently -> WAITING
            else -> NEEDS_UPDATE
        }
        !state.front -> OPEN_APP
        else -> READY
    }

    fun submitLabel(action: String): String = when (action) {
        "search" -> "Search"
        "go" -> "Go"
        "send" -> "Send"
        "next" -> "Next"
        else -> "Done"
    }

    fun imeAction(action: String): ImeAction = when (action) {
        "search" -> ImeAction.Search
        "go" -> ImeAction.Go
        "send" -> ImeAction.Send
        "next" -> ImeAction.Next
        "none" -> ImeAction.Default
        else -> ImeAction.Done
    }
}

/** Visibility is independent of the media bar, sheet, page or TV player state. */
internal object TvLinkRemoteVisibility {
    fun visible(userRequestedOpen: Boolean, tvLinkAvailable: Boolean): Boolean =
        userRequestedOpen && tvLinkAvailable
}

/**
 * Process-level remote screen request. The screen is hosted from the activity-root overlay, not
 * inside the media bar/sheet/player, so it survives player close, episode changes, navigation and
 * activity rotation until the user closes it or TV Link is gone.
 */
internal object TvLinkRemoteHost {
    private val mutableTvName = MutableStateFlow<String?>(null)
    val tvName: StateFlow<String?> = mutableTvName

    fun open(tvName: String) {
        if (TvLink.phoneRemote == null) return
        mutableTvName.value = tvName.trim().take(64).ifBlank { "TV" }
    }

    fun close() {
        mutableTvName.value = null
    }

    internal fun clear() {
        mutableTvName.value = null
    }
}

@Composable
internal fun TvLinkRemoteDialog(tvName: String, onDismiss: () -> Unit) {
    val controller = TvLink.phoneRemote
    if (controller == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val state by controller.state.collectAsState()
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(state.linked) {
        waited = false
        delay(3_000L)
        waited = true
    }
    var waitedForLink by remember { mutableStateOf(false) }
    LaunchedEffect(state.linked) {
        waitedForLink = false
        delay(RemoteScreenText.LINK_LOST_GRACE_MS)
        waitedForLink = true
    }
    // Closing the screen mid-hold must release the key (queued off the main thread by the controller).
    DisposableEffect(controller) { onDispose { controller.releaseHeld() } }
    // Re-evaluate "heard from the TV recently" while the TV is unconfirmed.
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(state.supported) {
        while (!state.supported) { delay(2_000L); tick++ }
    }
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
        // Do not keep focus in the page search box behind this dialog.
        clearActivityFocusAndKeyboard(activity)
        onDispose { clearActivityFocusAndKeyboard(activity) }
    }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler(onBack = dismiss)
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            TvLinkRemoteContent(
                state = state,
                tvName = tvName,
                waitedForStatus = waited,
                tvHeardRecently = tick >= 0 && controller.heardRecently(),
                waitedForLink = waitedForLink,
                onKeyDown = controller::keyDown,
                onKeyUp = controller::keyUp,
                onTap = controller::tap,
                onText = controller::setText,
                onSubmit = controller::submit,
                onClose = dismiss,
            )
        }
    }
}

@Composable
internal fun TvLinkRemoteContent(
    state: PhoneRemoteState,
    tvName: String,
    waitedForStatus: Boolean,
    tvHeardRecently: Boolean,
    waitedForLink: Boolean = waitedForStatus,
    onKeyDown: (RemoteKeyCode) -> Unit,
    onKeyUp: (RemoteKeyCode) -> Unit,
    onTap: (RemoteKeyCode) -> Unit,
    onText: (String) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
) {
    val usable = state.linked && state.supported && state.front
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding(),
    ) {
        val landscape = maxWidth > maxHeight
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${RemoteScreenText.TITLE} · ${tvName.ifBlank { "TV" }}",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        RemoteScreenText.status(state, waitedForStatus, tvHeardRecently, waitedForLink),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (usable) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(width = 96.dp, height = 56.dp)
                        .semantics { contentDescription = RemoteScreenText.CLOSE },
                ) { Text("Close") }
            }
            state.edit?.let { edit ->
                RemoteTextBox(state, edit.gen, edit.password, edit.hint, edit.action, onText, onSubmit)
            }
            if (landscape) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DPad(usable, state, onKeyDown, onKeyUp, onTap)
                    Actions(usable, state, onKeyDown, onKeyUp, onTap)
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    DPad(usable, state, onKeyDown, onKeyUp, onTap)
                    Actions(usable, state, onKeyDown, onKeyUp, onTap)
                }
            }
        }
    }
}

@Composable
private fun RemoteTextBox(
    state: PhoneRemoteState,
    gen: Long,
    password: Boolean,
    hint: String?,
    action: String,
    onText: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    var field by remember(gen) { mutableStateOf(TextFieldValue(state.text, TextRange(state.text.length))) }
    LaunchedEffect(state.text) {
        if (state.text != field.text) field = TextFieldValue(state.text, TextRange(state.text.length))
    }
    val label = hint?.takeIf { it.isNotBlank() } ?: "Type on the TV"
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = {
        focus.clearFocus(force = true)
        keyboard?.hide()
        clearActivityFocusAndKeyboard(context.findUnderlyingActivity())
        onSubmit()
    }
    OutlinedTextField(
        value = field,
        onValueChange = {
            field = it
            onText(it.text)
        },
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Text for the TV: $label" },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
            imeAction = RemoteScreenText.imeAction(action),
        ),
        keyboardActions = KeyboardActions(
            onSearch = { submit() }, onDone = { submit() }, onGo = { submit() },
            onSend = { submit() }, onNext = { submit() },
        ),
    )
    if (action != "none") {
        Button(
            onClick = { submit() },
            modifier = Modifier.fillMaxWidth().widthIn(min = 56.dp),
        ) { Text(RemoteScreenText.submitLabel(action)) }
    }
}

@Composable
private fun DPad(
    enabled: Boolean,
    state: PhoneRemoteState,
    onDown: (RemoteKeyCode) -> Unit,
    onUp: (RemoteKeyCode) -> Unit,
    onTap: (RemoteKeyCode) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RemoteKeyButton("Up", "▲", RemoteKeyCode.up, enabled, state, onDown, onUp, onTap)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RemoteKeyButton("Left", "◀", RemoteKeyCode.left, enabled, state, onDown, onUp, onTap)
            RemoteKeyButton("OK, hold for menu", "OK", RemoteKeyCode.ok, enabled, state, onDown, onUp, onTap)
            RemoteKeyButton("Right", "▶", RemoteKeyCode.right, enabled, state, onDown, onUp, onTap)
        }
        RemoteKeyButton("Down", "▼", RemoteKeyCode.down, enabled, state, onDown, onUp, onTap)
    }
}

@Composable
private fun Actions(
    enabled: Boolean,
    state: PhoneRemoteState,
    onDown: (RemoteKeyCode) -> Unit,
    onUp: (RemoteKeyCode) -> Unit,
    onTap: (RemoteKeyCode) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteKeyButton("Back", "Back", RemoteKeyCode.back, enabled, state, onDown, onUp, onTap)
            RemoteKeyButton("CloudStream home", "Home", RemoteKeyCode.home, enabled, state, onDown, onUp, onTap)
            RemoteKeyButton("Play or pause", "⏯", RemoteKeyCode.playPause, enabled, state, onDown, onUp, onTap)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteKeyButton("Volume down", "Vol −", RemoteKeyCode.volumeDown, enabled && state.volume, state, onDown, onUp, onTap)
            RemoteKeyButton("Volume up", "Vol +", RemoteKeyCode.volumeUp, enabled && state.volume, state, onDown, onUp, onTap)
        }
    }
}

/**
 * Press = key down on the TV, hold = repeat/long press, release = key up; a tick of haptic feedback
 * on press. TalkBack double-tap sends a single tap.
 */
@Composable
private fun RemoteKeyButton(
    description: String,
    label: String,
    key: RemoteKeyCode,
    enabled: Boolean,
    state: PhoneRemoteState,
    onDown: (RemoteKeyCode) -> Unit,
    onUp: (RemoteKeyCode) -> Unit,
    onTap: (RemoteKeyCode) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val held = state.heldKey == key
    Surface(
        modifier = Modifier
            .size(width = 80.dp, height = 64.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                role = Role.Button
                if (!enabled) disabled() else onClick(label = description) { onTap(key); true }
            }
            .pointerInput(enabled, key) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onDown(key)
                    try {
                        awaitRelease()
                    } finally {
                        onUp(key)
                    }
                })
            },
        shape = MaterialTheme.shapes.medium,
        color = if (held) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (held) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (enabled) 1f else 0.3f)),
        tonalElevation = if (enabled) 2.dp else 0.dp,
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            Text(
                label,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )
        }
    }
}
