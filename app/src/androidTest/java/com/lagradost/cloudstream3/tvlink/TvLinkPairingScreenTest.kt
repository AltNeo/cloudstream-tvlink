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
    private val invite = "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
        "&psk=${"07".repeat(32)}&exp=2000&n=Living%20Room%20TV"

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
    fun tv_screen_shows_qr_and_optional_selectable_link() {
        val events = mutableListOf<TvLinkUiEvent>()
        val state = TvLinkUiState(
            TvLinkUiRole.TV,
            qr = TvLinkQrPayload(invite),
            showInviteText = true,
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { TvLinkPairingScreen(state) { events += it } }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            assertTrue(root.findAccessibilityNodeInfosByText("Waiting for phone...").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Pairing QR code").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText(invite).isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Hide pairing link").isNotEmpty())
            val toggle = root.findAccessibilityNodeInfosByText("Hide pairing link")
                .firstOrNull { it.isFocusable }
            assertTrue(toggle != null && toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            assertTrue(events.any { it == TvLinkUiEvent.ToggleInviteText })
        }
    }

    @Test
    fun phone_screen_exposes_saved_tv_pair_and_address_controls() {
        val state = TvLinkUiState(
            TvLinkUiRole.PHONE,
            pairedPeerId = "tv-1",
            peers = listOf(TvLinkUiPeer("tv-1", "Living Room TV", "192.0.2.14:46910")),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { TvLinkPairingScreen(state) {} }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            assertTrue(root.findAccessibilityNodeInfosByText("Saved TVs").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Living Room TV").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Reconnect").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Forget").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Pairing link").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Pair with TV").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Connect by address").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("TV address").isNotEmpty())
        }
    }
}
