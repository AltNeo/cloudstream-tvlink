package com.lagradost.cloudstream3.tvlink

import androidx.activity.ComponentActivity

internal object TvLink {
    /** Attaches an eligible app activity once on the main thread. */
    fun attach(activity: ComponentActivity) {
        throw NotImplementedError("TVLINK-RED:app_hosts_share_one_tv_link_runtime")
    }

    /** Returns the shared state initialized by an eligible activity, without initializing it. */
    suspend fun awaitState(): ObservedTvLinkState =
        throw NotImplementedError("TVLINK-RED:app_hosts_share_one_tv_link_runtime")
}
