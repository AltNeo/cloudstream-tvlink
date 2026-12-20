package com.lagradost.cloudstream3.tvlink

import kotlinx.coroutines.flow.StateFlow

internal interface ObservedTvLinkState : TvLinkStateContract {
    val pairedPeerCount: StateFlow<Int>
}
