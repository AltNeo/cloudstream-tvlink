package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import java.util.Collections
import java.util.WeakHashMap

/**
 * P1.5a minimal player port hook: one-shot forced initial link, scoped per generator/session.
 * Only the preferred initial-link handoff lives here; remote-control port methods are P2.
 */
class PlayerRemotePort {
    /**
     * Consumes the forced initial link for [generator] if armed; otherwise runs the
     * normal upstream [fallback] selection. Once consumed, later calls use [fallback].
     */
    fun initialLink(
        generator: VideoGenerator<*>?,
        fallback: () -> VideoLink?,
    ): VideoLink? = PlayerRemotePort.takeForcedInitialLink(generator) ?: fallback()

    companion object {
        private val forcedInitialLinks: MutableMap<VideoGenerator<*>, VideoLink> =
            Collections.synchronizedMap(WeakHashMap<VideoGenerator<*>, VideoLink>())

        /** Arms [link] for exactly the next initial selection of [generator]. */
        fun forceInitialLink(generator: VideoGenerator<*>, link: VideoLink) {
            forcedInitialLinks[generator] = link
        }

        /** Clears an unused forced link, e.g. when launch fails before the player consumes it. */
        fun clearForcedInitialLink(generator: VideoGenerator<*>?) {
            if (generator != null) {
                forcedInitialLinks.remove(generator)
            }
        }

        /** Consumes the forced link once; null when no handoff link is armed. */
        fun takeForcedInitialLink(generator: VideoGenerator<*>?): VideoLink? {
            if (generator == null) return null
            return forcedInitialLinks.remove(generator)
        }
    }
}
