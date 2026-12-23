package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog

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

/** Outbound session transport port; real owner supplies Noise/authenticated send semantics later. */
interface ProfileBindingTransport {
    fun sendOffer(offer: ProfileBindingOffer): Boolean
    fun sendQuote(quote: ProfileBindingQuote): Boolean
    fun sendDecision(decision: ProfileBindingDecision): Boolean
    fun sendStatus(status: HandoffStatus): Boolean
}

data class ProfileBindingPromptData(
    val requestId: String,
    val phoneProfile: String,
    val tvName: String,
    val tvProfile: String,
) {
    override fun toString(): String =
        "ProfileBindingPromptData(requestIdPresent=${requestId.isNotBlank()}, role=TV)"
}

enum class ProfileBindingOutcome {
    APPROVED,
    DECLINED,
    PIN_LOCKED,
    SAVE_FAILED,
    NOT_READY,
    MISMATCH,
    TIMED_OUT,
}

data class ProfileBindingResult(
    val requestId: String?,
    val outcome: ProfileBindingOutcome,
) {
    override fun toString(): String =
        "ProfileBindingResult(requestIdPresent=${requestId != null}, outcome=$outcome)"
}

/**
 * TV-side explicit profile-binding consent handler.
 *
 * A fresh random 128-bit binding id is issued for each quote. TV OK is a local UI
 * event and phone approval is a separate inbound wire decision; only both sources
 * for the same request + quote id + bound session/peer + current unlocked profile
 * can durably persist. The TV approved ack is sent only after durable persist.
 */
class ProfileBindingHandler(
    private val store: ProfileBindingStore,
    private val transport: ProfileBindingTransport,
    private val newBindingId: () -> String = { ProfileBindingStore.newBindingId() },
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private class Pending(
        val requestId: String,
        val bindingId: String,
        val peerId: String,
        val sessionToken: String,
        val sessionGeneration: Long,
        val phoneProfile: ProfileSnapshot,
        val tvProfile: ProfileSnapshot,
        val tvName: String,
        val startedAtMillis: Long,
        var promptVisible: Boolean = false,
        var phoneDecision: ProfileBindingDecision? = null,
        var tvDecision: ProfileBindingDecision? = null,
        var finalized: Boolean = false,
    )

    private val lock = Any()
    private var pending: Pending? = null

    @Volatile
    var onPromptChanged: ((ProfileBindingPromptData?) -> Unit)? = null

    @Volatile
    var onResult: ((ProfileBindingResult) -> Unit)? = null

    val activeRequestId: String?
        get() = synchronized(lock) { pending?.requestId }

    val hasVisiblePrompt: Boolean
        get() = synchronized(lock) { pending?.promptVisible == true }

    fun onOffer(offer: ProfileBindingOffer, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            if (session.localProfile?.locked == true) {
                clearPendingLocked(emitPromptClear = true, result = null)
                emitResult(offer.requestId, ProfileBindingOutcome.PIN_LOCKED)
                return false
            }
            if (!session.isConsentEligible()) {
                clearPendingLocked(emitPromptClear = true, result = null)
                emitResult(offer.requestId, ProfileBindingOutcome.NOT_READY)
                return false
            }
            val tvProfile = session.localProfile ?: return false
            if (!ProfileBindingBounds.isValidProfile(tvProfile)) return false
            try {
                HandoffValidation.validateOffer(offer)
            } catch (_: WireFormatException) {
                return false
            }
            val phoneProfile = ProfileSnapshot(
                accountKeyIndex = offer.phoneAccountKeyIndex,
                profileName = offer.phoneProfileName,
                locked = false,
            )
            if (!ProfileBindingBounds.isValidProfile(phoneProfile)) return false

            // One active consent op at a time: a second Offer never replaces the first op,
            // prompt, session or absolute deadline. Reject the second explicitly to the phone
            // with a decline for its own request id only (never for the active request id).
            val active = pending
            if (active != null) {
                if (offer.requestId != active.requestId) {
                    try {
                        transport.sendDecision(
                            ProfileBindingDecision(offer.requestId, approved = false),
                        )
                    } catch (error: Exception) {
                        // Best effort; the second sender also ends on its own local failure/deadline.
                        TvLinkFailureLog.log("consent-second-offer", error)
                    }
                }
                return false
            }

            val bindingId = newBindingId()
            if (!HandoffValidation.isValidBindingId(bindingId)) {
                emitResult(offer.requestId, ProfileBindingOutcome.SAVE_FAILED)
                return false
            }
            val quote = ProfileBindingQuote(
                requestId = offer.requestId,
                tvAccountKeyIndex = tvProfile.accountKeyIndex,
                tvProfileName = tvProfile.profileName,
                tvName = session.localDeviceName,
                phoneName = offer.phoneName,
                bindingId = bindingId,
            )
            try {
                HandoffValidation.validateQuote(quote)
            } catch (_: WireFormatException) {
                return false
            }
            clearPendingLocked(emitPromptClear = true, result = null)
            if (!transport.sendQuote(quote)) {
                emitResult(offer.requestId, ProfileBindingOutcome.NOT_READY)
                return false
            }
            pending = Pending(
                requestId = offer.requestId,
                bindingId = bindingId,
                peerId = session.authenticatedPeerId,
                sessionToken = session.sessionToken,
                sessionGeneration = session.sessionGeneration,
                phoneProfile = phoneProfile,
                tvProfile = tvProfile,
                tvName = session.localDeviceName,
                startedAtMillis = clockMillis(),
            )
            onPromptChanged?.invoke(
                ProfileBindingPromptData(
                    requestId = offer.requestId,
                    phoneProfile = phoneProfile.profileName,
                    tvName = session.localDeviceName,
                    tvProfile = tvProfile.profileName,
                ),
            )
            true
        }

    fun onTvPromptVisible(requestId: String): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (current.requestId != requestId) return false
        current.promptVisible = true
        true
    }

    fun onTvPromptHidden(requestId: String? = null): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (requestId != null && current.requestId != requestId) return false
        clearPendingLocked(emitPromptClear = true, result = null)
        true
    }

    fun onTvOk(requestId: String, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            val current = pending ?: return false
            if (current.requestId != requestId) return false
            if (!contextMatchesLocked(current, session)) {
                val outcome = when {
                    session.localProfile?.locked == true -> ProfileBindingOutcome.PIN_LOCKED
                    !sessionMatchesKeyLocked(current, session) -> null
                    else -> ProfileBindingOutcome.MISMATCH
                }
                clearPendingLocked(emitPromptClear = true, result = outcome)
                return false
            }
            if (!current.promptVisible) return false
            if (current.tvDecision != null) return false
            current.tvDecision = ProfileBindingDecision(
                requestId = requestId,
                approved = true,
                bindingId = current.bindingId,
            )
            val phoneDecision = current.phoneDecision
            if (phoneDecision != null) {
                return finalizeTvLocked(current, phoneDecision)
            }
            true
        }

    fun onPhoneDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            val current = pending ?: return false
            try {
                HandoffValidation.validateDecision(decision)
            } catch (_: WireFormatException) {
                return false
            }
            if (decision.requestId != current.requestId) return false
            if (!sessionMatchesKeyLocked(current, session)) {
                clearPendingLocked(emitPromptClear = true, result = null)
                return false
            }
            if (!contextMatchesLocked(current, session)) {
                val outcome = when {
                    session.localProfile?.locked == true -> ProfileBindingOutcome.PIN_LOCKED
                    else -> ProfileBindingOutcome.MISMATCH
                }
                clearPendingLocked(emitPromptClear = true, result = outcome)
                return false
            }
            if (!decision.approved) {
                clearPendingLocked(emitPromptClear = true, result = ProfileBindingOutcome.DECLINED)
                return true
            }
            // Never approve from an arbitrary/unquoted wire binding id.
            if (decision.bindingId != current.bindingId) return false
            if (current.phoneDecision != null) return false
            current.phoneDecision = decision
            val tvDecision = current.tvDecision
            if (tvDecision != null) {
                return finalizeTvLocked(current, decision)
            }
            true
        }

    fun onTvCancel(requestId: String, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            val current = pending ?: return false
            if (current.requestId != requestId) return false
            val notify = sessionMatchesKeyLocked(current, session) &&
                session.pinned && session.authenticated
            clearPendingLocked(emitPromptClear = true, result = ProfileBindingOutcome.DECLINED)
            if (notify) {
                transport.sendDecision(ProfileBindingDecision(requestId, approved = false))
            }
            true
        }

    fun onLocalStateChanged(session: ProfileBindingSessionContext?): Boolean =
        synchronized(lock) {
            val current = pending ?: return false
            if (session != null && contextMatchesLocked(current, session)) return false
            val outcome = when {
                session == null -> null
                session.localProfile?.locked == true -> ProfileBindingOutcome.PIN_LOCKED
                !sessionMatchesKeyLocked(current, session) -> null
                else -> ProfileBindingOutcome.MISMATCH
            }
            clearPendingLocked(emitPromptClear = true, result = outcome)
            true
        }

    fun checkTimeout(nowMillis: Long = clockMillis()): Boolean = synchronized(lock) {
        val current = pending ?: return false
        if (nowMillis - current.startedAtMillis < PROFILE_CONSENT_TIMEOUT_MS) return false
        clearPendingLocked(emitPromptClear = true, result = ProfileBindingOutcome.TIMED_OUT)
        transport.sendDecision(ProfileBindingDecision(current.requestId, approved = false))
        true
    }

    fun forgetPeer(authenticatedPeerId: String): Boolean = synchronized(lock) {
        val removed = store.forgetPeer(authenticatedPeerId)
        if (pending?.peerId == authenticatedPeerId) {
            clearPendingLocked(emitPromptClear = true, result = null)
        }
        removed
    }

    private fun finalizeTvLocked(
        current: Pending,
        phoneDecision: ProfileBindingDecision,
    ): Boolean {
        if (current.finalized) return false
        val tvDecision = current.tvDecision ?: return false
        current.finalized = true
        val persisted = store.recordApprovedBinding(
            authenticatedPeerId = current.peerId,
            requestId = current.requestId,
            bindingId = current.bindingId,
            phoneProfile = current.phoneProfile,
            tvProfile = current.tvProfile,
            phoneDecision = phoneDecision,
            tvDecision = tvDecision,
        )
        if (!persisted) {
            clearPendingLocked(emitPromptClear = true, result = ProfileBindingOutcome.SAVE_FAILED)
            transport.sendDecision(ProfileBindingDecision(current.requestId, approved = false))
            return false
        }
        clearPendingLocked(emitPromptClear = true, result = ProfileBindingOutcome.APPROVED)
        // Approved ack is sent only after durable persistence.
        transport.sendDecision(
            ProfileBindingDecision(
                requestId = current.requestId,
                approved = true,
                bindingId = current.bindingId,
            ),
        )
        return true
    }

    private fun sessionMatchesKeyLocked(current: Pending, session: ProfileBindingSessionContext): Boolean =
        session.matchesBoundSession(current.peerId, current.sessionToken, current.sessionGeneration)

    private fun contextMatchesLocked(current: Pending, session: ProfileBindingSessionContext): Boolean =
        session.isConsentEligible() &&
            sessionMatchesKeyLocked(current, session) &&
            session.localProfile?.accountKeyIndex == current.tvProfile.accountKeyIndex &&
            session.localProfile?.profileName == current.tvProfile.profileName

    private fun clearPendingLocked(emitPromptClear: Boolean, result: ProfileBindingOutcome?) {
        val current = pending
        pending = null
        if (emitPromptClear && current != null) {
            onPromptChanged?.invoke(null)
        }
        if (result != null) {
            emitResult(current?.requestId, result)
        }
    }

    private fun emitResult(requestId: String?, outcome: ProfileBindingOutcome) {
        onResult?.invoke(ProfileBindingResult(requestId, outcome))
    }
}
