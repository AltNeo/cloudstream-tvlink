package com.lagradost.cloudstream3.tvlink

/**
 * The app shares this state for pairing and discovery. Observe completed trust writes and removals
 * through pairedPeerCount. Initialize and perform persistent operations off the main thread.
 */
internal fun observeTvLinkState(state: TvLinkStateContract): ObservedTvLinkState =
    throw NotImplementedError("TVLINK-RED:discovery_counts_committed_trust")
