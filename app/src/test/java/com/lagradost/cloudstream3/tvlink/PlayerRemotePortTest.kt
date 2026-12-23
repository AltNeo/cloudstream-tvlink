package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PlayerRemotePortTest {
    private class TestGenerator : VideoGenerator<String>(emptyList()) {
        override val hasCache: Boolean = false
        override val canSkipLoading: Boolean = false
        override fun getId(index: Int): Int? = null
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean,
        ): Boolean = true
    }

    @Suppress("DEPRECATION")
    private fun link(name: String, url: String): ExtractorLink = ExtractorLink(
        source = "Placeholder",
        name = name,
        url = url,
        referer = "https://media.example/watch",
        quality = 720,
        type = ExtractorLinkType.VIDEO,
    )

    private fun videoLink(link: ExtractorLink): VideoLink =
        Pair<ExtractorLink?, ExtractorUri?>(link, null)

    @Test
    fun remote_port_hands_forced_initial_link_once_and_clears() {
        val port = PlayerRemotePort()
        val generatorA = TestGenerator()
        val generatorB = TestGenerator()
        val unhandedGenerator = TestGenerator()

        val preferredALink = link("Preferred A", "https://media.example/preferred-a.mp4")
        val preferredBLink = link("Preferred B", "https://media.example/preferred-b.mp4")
        val normalLink = link("Normal", "https://media.example/normal.mp4")
        val normal = videoLink(normalLink)
        val preferredA = videoLink(preferredALink)
        val preferredB = videoLink(preferredBLink)

        // Independent generators keep independent forced links.
        PlayerRemotePort.forceInitialLink(generatorA, preferredA)
        PlayerRemotePort.forceInitialLink(generatorB, preferredB)

        var fallbackCalls = 0
        val firstA = port.initialLink(generatorA) {
            fallbackCalls += 1
            normal
        }
        assertSame(preferredA, firstA)
        assertSame(preferredA.first, firstA?.first)
        assertEquals(0, fallbackCalls)

        // Generator B is still armed after A consumed its link.
        val firstB = port.initialLink(generatorB) {
            fallbackCalls += 1
            normal
        }
        assertSame(preferredB, firstB)
        assertEquals(0, fallbackCalls)

        // After the one-shot handoff, normal selection resumes.
        val secondA = port.initialLink(generatorA) {
            fallbackCalls += 1
            normal
        }
        assertSame(normal, secondA)
        assertEquals(1, fallbackCalls)
        assertNull(PlayerRemotePort.takeForcedInitialLink(generatorA))

        // Clear on launch failure: no stale forced link is handed to the next attempt.
        PlayerRemotePort.forceInitialLink(generatorA, preferredA)
        PlayerRemotePort.clearForcedInitialLink(generatorA)
        val afterClear = port.initialLink(generatorA) {
            fallbackCalls += 1
            normal
        }
        assertSame(normal, afterClear)
        assertEquals(2, fallbackCalls)

        // No handoff at all leaves the normal initial selection unchanged.
        val withoutHandoff = port.initialLink(unhandedGenerator) {
            fallbackCalls += 1
            normal
        }
        assertSame(normal, withoutHandoff)
        assertEquals(3, fallbackCalls)
    }
}
