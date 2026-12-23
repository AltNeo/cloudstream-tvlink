package com.lagradost.cloudstream3.tvlink

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.MainActivity
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLinkBindingConsentUiTest {
    private val prompt = BindingConsentPrompt("req-1", "Alex", "Living Room TV", "Family", BindingConsentRole.TV)

    @Test
    fun tv_consent_screen_focuses_ok_and_cancel_reachable() {
        val allowed = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    TvLinkBindingConsent(prompt, { allowed += it }, { cancelled += it })
                }
            }
            assertNotNull(waitForNode("Play as Alex on Living Room TV, profile Family?"))
            val ok = waitForNode("OK") { it.isFocusable }
            assertNotNull("OK must exist and be focusable", ok)
            assertTrue("OK must hold initial focus", waitUntil { waitForNode("OK") { it.isFocused } != null })
            assertNotNull("Cancel must be reachable", waitForNode("Cancel") { it.isFocusable })
            assertTrue(ok!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(waitUntil { allowed.isNotEmpty() })
            assertEquals(listOf("req-1"), allowed.toList())
            assertTrue(cancelled.isEmpty())
        }
    }

    private fun waitForNode(text: String, accept: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val end = SystemClock.uptimeMillis() + 10_000
        do {
            val node = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.firstOrNull(accept)
            if (node != null) return node
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < end)
        return null
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + 10_000
        do {
            if (condition()) return true
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < end)
        return false
    }
}
