package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget

/**
 * Wiring bridge between the phone runtime flows and [PlayerSessionCoordinator]. Every delivery
 * re-reads the current runtime target list instead of trusting a captured collector emission, so
 * a delayed old/null target emission can never disconnect a replacement session.
 */
internal class PlayerRuntimeSessionSync(
    private val coordinator: PlayerSessionCoordinator,
    private val targets: () -> List<TvLinkPhoneTarget>,
) {
    fun onTargetsEmitted(@Suppress("UNUSED_PARAMETER") captured: List<TvLinkPhoneTarget>) {
        coordinator.onLiveTarget(targets().firstOrNull()?.toPlayerRemoteSession())
    }

    fun onSnapshot(target: TvLinkPhoneTarget, snapshot: PlayerSnapshot) {
        val current = targets().firstOrNull()?.toPlayerRemoteSession()
        coordinator.onLiveTarget(current)
        val expected = target.toPlayerRemoteSession()
        if (current != null && current.sameSession(expected)) {
            coordinator.onSnapshot(expected, snapshot)
        }
    }
}
