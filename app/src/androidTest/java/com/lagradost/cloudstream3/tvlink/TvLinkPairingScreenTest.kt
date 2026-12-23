package com.lagradost.cloudstream3.tvlink

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.MainActivity
import org.junit.Assert.assertNotNull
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
                activity.setContent { TvLinkPairingScreen(TvLinkUiState(TvLinkUiRole.TV)) { synchronized(events) { events += it } } }
            }
            val button = waitForNode("Pair a phone") { it.isFocusable }
            assertNotNull("Pair a phone must be focusable", button)
            assertTrue(button!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(waitUntil { synchronized(events) { events.any { it == TvLinkUiEvent.IssueQr } } })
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
                activity.setContent { TvLinkPairingScreen(state) { synchronized(events) { events += it } } }
            }
            waitForNode("Waiting for phone...")
            val root = requireRoot()
            assertTrue(root.findAccessibilityNodeInfosByText("Waiting for phone...").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Pairing QR code").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText(invite).isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Hide pairing link").isNotEmpty())
            val toggle = waitForNode("Hide pairing link") { it.isFocusable }
            assertTrue(toggle != null && toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(waitUntil { synchronized(events) { events.any { it == TvLinkUiEvent.ToggleInviteText } } })
        }
    }

    @Test
    fun tv_screen_shows_paired_phone_list_and_keeps_primary_control_focusable() {
        val state = TvLinkUiState(
            TvLinkUiRole.TV,
            status = TvLinkUiStatus.READY,
            pairedPhoneName = "Pixel 9",
            peers = listOf(TvLinkUiPeer("p-1", "Pixel 9")),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { TvLinkPairingScreen(state) {} }
            }
            waitForNode("Paired with Pixel 9")
            val root = requireRoot()
            assertTrue(root.findAccessibilityNodeInfosByText("Paired phones").isNotEmpty())
            assertTrue(root.findAccessibilityNodeInfosByText("Pixel 9").isNotEmpty())
            assertNotNull(waitForNode("Pair another phone") { it.isFocusable })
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
            waitForNode("Saved TVs")
            val root = requireRoot()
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

    /** Polls a fresh active-window root until a node with [text] matching [accept] appears. */
    private fun waitForNode(
        text: String,
        accept: (AccessibilityNodeInfo) -> Boolean = { true },
    ): AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val expiresAt = SystemClock.uptimeMillis() + WAIT_MILLIS
        do {
            val node = automation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull(accept)
            if (node != null) return node
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < expiresAt)
        return null
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val expiresAt = SystemClock.uptimeMillis() + WAIT_MILLIS
        do {
            if (condition()) return true
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < expiresAt)
        return false
    }

    private fun requireRoot(): AccessibilityNodeInfo {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val expiresAt = SystemClock.uptimeMillis() + WAIT_MILLIS
        do {
            automation.rootInActiveWindow?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < expiresAt)
        throw AssertionError("No active window root within ${WAIT_MILLIS}ms")
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
