package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import kotlinx.coroutines.flow.StateFlow

enum class TvLinkPhoneStatus { UNAVAILABLE, CONNECTING, READY }

data class TvLinkPhoneState(
    val status: TvLinkPhoneStatus = TvLinkPhoneStatus.UNAVAILABLE,
    val peerId: String? = null,
    val endpoint: ManualEndpoint? = null,
) {
    val receiverAvailable: Boolean get() = status == TvLinkPhoneStatus.READY
}

/**
 * Observable phone connection state and actions for the settings UI. Status is READY only after
 * pinned IK authentication and Hello validation; failures report UNAVAILABLE.
 */
internal interface TvLinkPhoneActions {
    val phoneState: StateFlow<TvLinkPhoneState>
    suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean
    suspend fun reconnectSaved(peerId: String): Boolean
    suspend fun connectManual(peerId: String, address: String): Boolean
    suspend fun forgetPeer(peerId: String): Boolean
    fun setForeground(foreground: Boolean)
    fun setPairedPeerCount(count: Int)
    fun close()
}
