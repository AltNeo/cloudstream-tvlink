package com.lagradost.cloudstream3.tvlink

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.cloudstream3.MainActivity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLinkDiscoveryAttachmentTest {
    @Test
    fun app_hosts_share_one_tv_link_runtime() {
        ActivityScenario.launch(MainActivity::class.java).use { main ->
            val mainState = attachedState()
            assertEquals(mainState.peers().size, mainState.pairedPeerCount.value)
            ActivityScenario.launch(TvLinkSettingsActivity::class.java).use { settings ->
                assertSame(mainState, attachedState())
                settings.recreate()
                assertSame(mainState, attachedState())
            }
            main.recreate()
            assertSame(mainState, attachedState())
        }
    }

    private fun attachedState(): ObservedTvLinkState =
        runBlocking { withTimeout(5_000) { TvLink.awaitState() } }
}
