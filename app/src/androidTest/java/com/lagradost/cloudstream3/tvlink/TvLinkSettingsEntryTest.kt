package com.lagradost.cloudstream3.tvlink

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLinkSettingsEntryTest {
    @Test
    fun settings_opens_role_specific_tv_link_screen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.navigate(R.id.navigation_settings) }

            val row = waitForText("TV Link") { it.isClickable }
            assertNotNull("Settings must expose a TV Link row", row)
            assertTrue(row!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))

            val pairing = waitForText("Show QR code", "Scan QR code") { it.isClickable }
            assertNotNull("The TV Link row must open a screen with the Show QR code (TV) or Scan QR code (phone) action", pairing)
        }
    }

    private fun waitForText(
        vararg labels: String,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val expiresAt = SystemClock.uptimeMillis() + 5_000
        do {
            val root = automation.rootInActiveWindow
            val node = labels.firstNotNullOfOrNull { label ->
                root?.findAccessibilityNodeInfosByText(label)?.firstOrNull(matches)
            }
            if (node != null) return node
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < expiresAt)
        return null
    }
}
