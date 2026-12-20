package com.lagradost.cloudstream3.tvlink

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.mihon.presentation.settings.SearchableSettings
import com.mihon.presentation.settings.widget.TextPreferenceWidget

class TvLinkSettingsActivity : ComponentActivity() {
    private var tvRole = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateTv()
        TvLink.attach(this)
        val role = if (isLayout(TV)) TvLinkUiRole.TV else TvLinkUiRole.PHONE
        tvRole = role == TvLinkUiRole.TV
        setContent {
            CloudStreamThemeAppSettings {
                TvLinkSettingsRoute(role = role)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (tvRole) TvLinkReceiverBridge.setPairingScreenVisible(true)
    }

    override fun onStop() {
        if (tvRole) TvLinkReceiverBridge.setPairingScreenVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        if (tvRole) TvLinkReceiverBridge.setPairingScreenVisible(false)
        super.onDestroy()
    }
}

@Composable
fun TvLinkSettingsEntry() {
    val context = LocalContext.current
    TextPreferenceWidget(
        title = "TV Link",
        icon = painterResource(R.drawable.ic_baseline_tv_24),
        onPreferenceClick = {
            SearchableSettings.highlightKey = null
            context.startActivity(Intent(context, TvLinkSettingsActivity::class.java))
        },
    )
}

@Composable
internal fun TvLinkSettingsRoute(
    role: TvLinkUiRole,
    reducer: TvLinkUiReducer = DefaultTvLinkUiReducer,
    onEffect: (TvLinkUiEffect) -> Unit = TvLinkRuntimeEffects::handle,
) {
    var state by remember(role) { mutableStateOf(TvLinkUiState(role)) }
    TvLinkPairingScreen(
        state = state,
        dispatch = { event ->
            val update = reducer.reduce(state, event)
            state = update.state
            update.effect?.let { effect ->
                onEffect(effect)
                if (effect is TvLinkUiEffect.RequestQr) {
                    val issued = TvLinkRuntimeEffects.issueQr(effect.generation)
                    if (issued != null) {
                        state = reducer.reduce(state, issued).state
                    }
                }
            }
        },
    )
}

internal object TvLinkRuntimeEffects {
    fun handle(effect: TvLinkUiEffect) {
        // The settings route handles RequestQr and dispatches QrIssued itself.
    }

    fun issueQr(generation: Int): TvLinkUiEvent? {
        val uri = TvLinkReceiverBridge.issuePairingOfferUri() ?: return null
        return TvLinkUiEvent.QrIssued(generation, TvLinkQrPayload(uri))
    }
}
