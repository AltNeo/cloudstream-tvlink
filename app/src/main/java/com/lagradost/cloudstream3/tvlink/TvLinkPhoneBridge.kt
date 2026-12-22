package com.lagradost.cloudstream3.tvlink

/** Lets persistent store revocation reach the active phone session owner. */
internal object TvLinkPhoneBridge {
    @Volatile
    private var runtime: TvLinkPhoneRuntime? = null

    fun install(runtime: TvLinkPhoneRuntime) {
        this.runtime = runtime
    }

    fun onPeerForgotten(peerId: String) {
        runtime?.onPeerForgotten(peerId)
    }
}
