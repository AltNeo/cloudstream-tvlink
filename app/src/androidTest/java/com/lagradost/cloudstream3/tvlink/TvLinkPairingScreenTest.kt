package com.lagradost.cloudstream3.tvlink

import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLinkPairingScreenTest {
    @Test
    fun tv_screen_exposes_focusable_pair_control() {
        val events = mutableListOf<TvLinkUiEvent>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { TvLinkPairingScreen(TvLinkUiState(TvLinkUiRole.TV)) { events += it } }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val nodes = root.findAccessibilityNodeInfosByText("Pair a phone")
            assertTrue(nodes.any { it.isFocusable && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) })
            instrumentation.waitForIdleSync()
            assertTrue(events.any { it == TvLinkUiEvent.IssueQr })
        }
    }

    @Test
    fun phone_screen_exposes_pair_and_saved_address_controls() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val state = TvLinkUiState(TvLinkUiRole.PHONE, pairedPeerId = "tv-1")
                activity.setContent { TvLinkPairingScreen(state) {} }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            assertTrue(root.findAccessibilityNodeInfosByText("Pair with TV").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("TV address").isNotEmpty())
        }
    }
}
