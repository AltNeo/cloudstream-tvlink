package com.lagradost.cloudstream3.tvlink

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * First-send profile binding consent, as a stateless component for a future overlay host.
 * It holds no persistence, has no timer, and never approves implicitly: only a press of
 * Allow (phone) or OK (TV) calls [onAllow]; Cancel and Back call [onCancel]. The host owns the
 * 60 s deadline and the wire exchange, and must show this only on an authorized foreground host.
 */
internal enum class BindingConsentRole { PHONE, TV }

/** Immutable pending consent. Names are display text only; no secrets belong here. */
internal class BindingConsentPrompt(
    val requestId: String,
    phoneProfile: String,
    tvName: String,
    tvProfile: String,
    val role: BindingConsentRole,
    phoneName: String = "",
) {
    val phoneProfile: String = BindingConsentText.clean(phoneProfile, "Profile")
    val tvName: String = BindingConsentText.clean(tvName, "TV")
    val tvProfile: String = BindingConsentText.clean(tvProfile, "Profile")
    val phoneName: String = if (phoneName.isBlank()) "" else BindingConsentText.clean(phoneName, "Phone")

    val text: String get() = BindingConsentText.prompt(phoneProfile, tvName, tvProfile)

    // Never print the request id or names into logs or diagnostics.
    override fun toString(): String = "BindingConsentPrompt(role=$role)"
}

/** All consent words in one place so both devices stay identical. */
internal object BindingConsentText {
    const val MAX_NAME_CHARS = 64
    const val ALLOW = "Allow"
    const val OK = "OK"
    const val CANCEL = "Cancel"
    const val DECLINED = "Profile binding declined"
    const val PIN_LOCKED = "PIN-locked profiles aren't supported"
    const val TIMED_OUT = "Profile consent timed out"

    fun prompt(phoneProfile: String, tvName: String, tvProfile: String): String =
        "Play as $phoneProfile on $tvName, profile $tvProfile?"

    fun sending(tvName: String): String = "Sending to $tvName..."

    /** Drops control/format characters (spoofing) and bounds length; falls back when empty. */
    fun clean(raw: String, fallback: String): String {
        val kept = StringBuilder()
        var count = 0
        var i = 0
        while (i < raw.length && count < MAX_NAME_CHARS) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
            ) {
                continue
            }
            kept.appendCodePoint(cp)
            count++
        }
        return kept.toString().trim().ifEmpty { fallback }
    }
}

internal data class BindingConsentControl(val id: String, val label: String, val initialFocus: Boolean)

/** Controls in DPAD order. TV starts on OK; Cancel is the next focus target. */
internal fun bindingConsentControls(role: BindingConsentRole): List<BindingConsentControl> = when (role) {
    BindingConsentRole.PHONE -> listOf(
        BindingConsentControl("allow", BindingConsentText.ALLOW, initialFocus = false),
        BindingConsentControl("cancel", BindingConsentText.CANCEL, initialFocus = false),
    )
    BindingConsentRole.TV -> listOf(
        BindingConsentControl("allow", BindingConsentText.OK, initialFocus = true),
        BindingConsentControl("cancel", BindingConsentText.CANCEL, initialFocus = false),
    )
}

@Composable
internal fun TvLinkBindingConsent(
    prompt: BindingConsentPrompt,
    onAllow: (requestId: String) -> Unit,
    onCancel: (requestId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // One decision per prompt: a repeated OK/Allow or a Cancel after it cannot send twice.
    var decided by remember(prompt.requestId) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val controls = bindingConsentControls(prompt.role)
    fun allow() {
        if (decided) return
        decided = true
        onAllow(prompt.requestId)
    }
    fun cancel() {
        if (decided) return
        decided = true
        onCancel(prompt.requestId)
    }
    BackHandler(enabled = !decided) { cancel() }
    LaunchedEffect(prompt.requestId) {
        if (prompt.role == BindingConsentRole.TV) runCatching { focusRequester.requestFocus() }
    }
    val tv = prompt.role == BindingConsentRole.TV
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (tv) Modifier.padding(horizontal = 48.dp, vertical = 32.dp) else Modifier.safeDrawingPadding())
                .padding(horizontal = if (tv) 0.dp else 20.dp, vertical = if (tv) 0.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (tv && prompt.phoneName.isNotEmpty()) {
                Text(
                    text = prompt.phoneName,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = prompt.text,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = if (tv) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                controls.forEach { control ->
                    val isAllow = control.id == "allow"
                    ConsentButton(
                        text = control.label,
                        onClick = { if (isAllow) allow() else cancel() },
                        enabled = !decided,
                        outlined = !isAllow,
                        modifier = if (control.initialFocus) Modifier.focusRequester(focusRequester) else Modifier,
                    )
                }
            }
        }
    }
}

/** Ring is the button's own border: follows its shape, absent when unfocused. */
@Composable
private fun ConsentButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean,
    outlined: Boolean,
    modifier: Modifier,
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
