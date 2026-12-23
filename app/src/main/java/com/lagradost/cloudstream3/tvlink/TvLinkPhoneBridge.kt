package com.lagradost.cloudstream3.tvlink

/** Lets persistent store revocation reach the active phone session owner. */
internal object TvLinkPhoneBridge {
    @Volatile
    private var runtime: TvLinkPhoneRuntime? = null
    @Volatile
    private var bindingStore: com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore? = null

    fun install(runtime: TvLinkPhoneRuntime?, bindingStore: com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore? = null) {
        this.runtime = runtime
        this.bindingStore = bindingStore
    }

    fun onPeerForgotten(peerId: String) {
        try { bindingStore?.forgetPeer(peerId) } catch (_: Throwable) {}
        runtime?.onPeerForgotten(peerId)
    }
}
