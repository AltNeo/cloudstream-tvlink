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

    @Volatile private var handoff: com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff? = null

    fun installHandoff(backend: com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff?) {
        handoff = backend
    }

    fun onPeerForgotten(peerId: String) {
        handoff?.onPeerForgotten(peerId)
        runtime?.onPeerForgotten(peerId)
        try { bindingStore?.forgetPeer(peerId) } catch (_: Throwable) {}
    }
}
