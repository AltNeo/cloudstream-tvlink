package com.lagradost.cloudstream3.tvlink

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
    private var controller: TvLinkUiController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateTv()
        TvLink.attach(this)
        val role = if (isLayout(TV)) TvLinkUiRole.TV else TvLinkUiRole.PHONE
        tvRole = role == TvLinkUiRole.TV
        val model = ViewModelProvider(
            this,
            viewModelFactory { initializer { TvLinkUiViewModel(role) } },
        )[TvLinkUiViewModel::class.java]
        controller = model.controller
        setContent {
            CloudStreamThemeAppSettings {
                TvLinkSettingsRoute(model.controller)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (tvRole) TvLinkReceiverBridge.setPairingScreenVisible(true)
    }

    override fun onStop() {
        if (tvRole) {
            // Leaving or hiding the screen invalidates the offer and clears the QR.
            controller?.dispatch(TvLinkUiEvent.Hidden)
            TvLinkReceiverBridge.setPairingScreenVisible(false)
        }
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
internal fun TvLinkSettingsRoute(controller: TvLinkUiController) {
    val state by controller.state.collectAsState()
    TvLinkPairingScreen(state = state, dispatch = controller::dispatch)
}

/** Survives rotation; cancels in-flight work and invalidates any TV offer when finished. */
internal class TvLinkUiViewModel(role: TvLinkUiRole) : ViewModel() {
    val controller = TvLinkUiController(
        role = role,
        backend = TvLinkRuntimeBackend(),
        scope = viewModelScope,
    ).also { it.start() }

    override fun onCleared() {
        controller.close()
    }
}
