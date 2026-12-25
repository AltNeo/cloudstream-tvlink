package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote

const val PROFILE_CONSENT_TIMEOUT_MS = 60_000L
const val PROFILE_PLAY_START_TIMEOUT_MS = 10_000L

/**
 * Authenticated session + current local host snapshot injected by the real session owner.
 * No field defaults are trusted: every consent gate requires explicit pinned/authenticated/
 * play-grant/eligibility/authorization/profile injection.
 */
data class ProfileBindingSessionContext(
    val authenticatedPeerId: String,
    val localDeviceId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
    val pinned: Boolean,
    val authenticated: Boolean,
    val playGranted: Boolean,
    val eligibleLocalHost: Boolean,
    val localAuthorized: Boolean,
    val localProfile: ProfileSnapshot?,
    val localDeviceName: String,
) {
    fun isValid(): Boolean =
        ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES) &&
            ProfileBindingBounds.isValidText(localDeviceId, ProfileBindingBounds.MAX_PEER_ID_BYTES) &&
            ProfileBindingBounds.isValidText(sessionToken, ProfileBindingBounds.MAX_PEER_ID_BYTES) &&
            sessionGeneration >= 1L &&
            ProfileBindingBounds.isValidText(localDeviceName, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES) &&
            localProfile != null &&
            ProfileBindingBounds.isValidProfile(localProfile)

    fun isConsentEligible(): Boolean =
        isValid() &&
            pinned &&
            authenticated &&
            playGranted &&
            eligibleLocalHost &&
            localAuthorized

    /** Existing matching approved binding path: consent host foreground is not required. */
    fun canSendWithBinding(): Boolean =
        isValid() &&
            pinned &&
            authenticated &&
            playGranted &&
            localAuthorized &&
            localProfile?.locked == false

    fun matchesBoundSession(peerId: String, token: String, generation: Long): Boolean =
        authenticatedPeerId == peerId && sessionToken == token && sessionGeneration == generation

    override fun toString(): String =
        "ProfileBindingSessionContext(peerPresent=${authenticatedPeerId.isNotBlank()}, " +
            "localDeviceIdPresent=${localDeviceId.isNotBlank()}, " +
            "tokenPresent=${sessionToken.isNotBlank()}, sessionGeneration=$sessionGeneration, " +
            "pinned=$pinned, authenticated=$authenticated, playGranted=$playGranted, " +
            "eligibleLocalHost=$eligibleLocalHost, localAuthorized=$localAuthorized, " +
            "localProfilePresent=${localProfile != null})"
}

interface ProfileBindingTransport {
    fun sendOffer(offer: ProfileBindingOffer): Boolean
    fun sendQuote(quote: ProfileBindingQuote): Boolean
    fun sendDecision(decision: ProfileBindingDecision): Boolean
    fun sendStatus(status: HandoffStatus): Boolean
}
