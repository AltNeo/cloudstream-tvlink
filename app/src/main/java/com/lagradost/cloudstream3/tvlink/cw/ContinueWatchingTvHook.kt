package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot

/** Minimal TV receiver hook for correlation fences and CW result delivery. */
internal interface ContinueWatchingTvHook {
    fun onHandoffReceipt(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean = true
    fun onHandoffBeforeWrite(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean = true
    fun onHandoffClaimNavigation(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean = true
    fun onHandoffLaunched(session: ReceiverSessionTransport, handoff: Handoff) {}
    fun onContinueWatchingResult(session: ReceiverSessionTransport, result: ContinueWatchingResult) {}
    fun onContinueWatchingSessionEnded(session: ReceiverSessionTransport) {}
    fun onContinueWatchingProfileChanged(session: ReceiverSessionTransport, profile: ProfileSnapshot?) {}
    fun onContinueWatchingPromptShown() {}
}

/** Port surface implemented by the receiver session owner for TV CW requests. */
internal interface ContinueWatchingTvPort {
    fun livePhones(): List<CwLivePhone>
    fun profileFor(phone: CwLivePhone): ProfileSnapshot?
    fun profileForSession(peerId: String, token: String, generation: Long): ProfileSnapshot?
    fun sendRequest(phone: CwLivePhone, request: ContinueWatchingRequest): Boolean
    fun sendCancel(phone: CwLivePhone, cancel: ContinueWatchingCancel): Boolean
}
