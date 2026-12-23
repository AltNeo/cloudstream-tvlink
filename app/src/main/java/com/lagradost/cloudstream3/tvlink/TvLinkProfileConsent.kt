package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.tvlink.handoff.PROFILE_CONSENT_TIMEOUT_MS
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingBounds
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingHandler
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingOutcome
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingPromptData
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingResult
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSide
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingTransport
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGate
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGateOutcome
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGateResult
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ProfileConsentRole { PHONE, TV }

internal const val PROFILE_BINDING_SAVE_FAILED = "Couldn't save profile binding"

data class ProfileConsentPrompt(
    val requestId: String,
    val phoneProfile: String,
    val tvName: String,
    val tvProfile: String,
    val role: ProfileConsentRole,
) {
    val text: String get() = BindingConsentText.prompt(phoneProfile, tvName, tvProfile)

    override fun toString(): String =
        "ProfileConsentPrompt(role=$role, requestIdPresent=${requestId.isNotBlank()})"
}

sealed interface ProfileBindingConsentUiState {
    data object Idle : ProfileBindingConsentUiState

    data class WaitingForQuote(val requestId: String) : ProfileBindingConsentUiState {
        override fun toString(): String = "WaitingForQuote(requestIdPresent=${requestId.isNotBlank()})"
    }

    data class Prompt(val prompt: ProfileConsentPrompt) : ProfileBindingConsentUiState {
        override fun toString(): String = "Prompt(role=${prompt.role})"
    }

    data class Sending(val requestId: String, val tvName: String) : ProfileBindingConsentUiState {
        override fun toString(): String = "Sending(requestIdPresent=${requestId.isNotBlank()})"
    }

    data class Status(val message: String, val requestId: String? = null) : ProfileBindingConsentUiState {
        override fun toString(): String = "Status(messageLength=${message.length})"
    }
}

/**
 * Observable phone/TV consent runtime core. It has no Android/session-owner wiring yet:
 * a future session owner injects authenticated session context + transport, and a UI
 * host observes [state] and reports local callbacks by requestId.
 */
class TvLinkProfileConsent(
    val role: ProfileConsentRole,
    private val store: ProfileBindingStore,
    private val transport: ProfileBindingTransport,
    newBindingId: () -> String = { ProfileBindingStore.newBindingId() },
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private class PhonePending(
        val requestId: String,
        val phoneProfile: ProfileSnapshot,
        val peerId: String,
        val sessionToken: String,
        val sessionGeneration: Long,
        val startedAtMillis: Long,
        val onApproved: (String) -> Unit,
        var quote: ProfileBindingQuote? = null,
        var localApproved: ProfileBindingDecision? = null,
        var remoteApproved: ProfileBindingDecision? = null,
        var finalized: Boolean = false,
    )

    private val lock = Any()
    private val mutableState = MutableStateFlow<ProfileBindingConsentUiState>(ProfileBindingConsentUiState.Idle)
    val state: StateFlow<ProfileBindingConsentUiState> = mutableState

    private val tvHandler: ProfileBindingHandler? = if (role == ProfileConsentRole.TV) {
        ProfileBindingHandler(store, transport, newBindingId, clockMillis).also { handler ->
            handler.onPromptChanged = { data -> onTvPromptChanged(data) }
            handler.onResult = { result -> onTvResult(result) }
        }
    } else {
        null
    }
    private var phonePending: PhonePending? = null
    @Volatile private var lastTvOutcomeValue: ProfileBindingOutcome? = null

    internal fun resetTvOutcome() {
        lastTvOutcomeValue = null
    }

    internal fun lastTvOutcome(): ProfileBindingOutcome? = lastTvOutcomeValue

    /** Maps the currently visible prompt to the existing consent UI component model. */
    internal fun bindingConsentPrompt(): BindingConsentPrompt? {
        val prompt = (mutableState.value as? ProfileBindingConsentUiState.Prompt)?.prompt ?: return null
        val uiRole = when (prompt.role) {
            ProfileConsentRole.PHONE -> BindingConsentRole.PHONE
            ProfileConsentRole.TV -> BindingConsentRole.TV
        }
        return BindingConsentPrompt(
            prompt.requestId,
            prompt.phoneProfile,
            prompt.tvName,
            prompt.tvProfile,
            uiRole,
        )
    }

    // ----- TV core API -----
    fun onOffer(offer: ProfileBindingOffer, session: ProfileBindingSessionContext): Boolean =
        tvHandler?.onOffer(offer, session) ?: false

    fun onPhoneDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean =
        tvHandler?.onPhoneDecision(decision, session) ?: false

    fun onTvOk(requestId: String, session: ProfileBindingSessionContext): Boolean =
        tvHandler?.onTvOk(requestId, session) ?: false

    fun onTvCancel(requestId: String, session: ProfileBindingSessionContext): Boolean =
        tvHandler?.onTvCancel(requestId, session) ?: false

    fun onTvPromptVisible(requestId: String): Boolean =
        tvHandler?.onTvPromptVisible(requestId) ?: false

    fun onTvPromptHidden(requestId: String? = null): Boolean =
        tvHandler?.onTvPromptHidden(requestId) ?: false

    // ----- Phone core API -----
    fun startPhoneConsent(
        requestId: String,
        phoneProfile: ProfileSnapshot,
        session: ProfileBindingSessionContext,
        onApproved: (String) -> Unit,
    ): Boolean = synchronized(lock) {
        if (role != ProfileConsentRole.PHONE) return false
        // A second start while an operation is active is rejected; first op state stays intact.
        if (phonePending != null) return false
        if (phoneProfile.locked || session.localProfile?.locked == true) {
            mutableState.value = ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED, requestId)
            return false
        }
        if (!ProfileBindingBounds.isValidOpaqueId(requestId, ProfileBindingBounds.MAX_REQUEST_ID_BYTES) ||
            !ProfileBindingBounds.isValidProfile(phoneProfile) ||
            !session.isConsentEligible() ||
            session.localProfile?.accountKeyIndex != phoneProfile.accountKeyIndex ||
            session.localProfile?.profileName != phoneProfile.profileName
        ) {
            return false
        }
        val offer = ProfileBindingOffer(
            requestId = requestId,
            phoneAccountKeyIndex = phoneProfile.accountKeyIndex,
            phoneProfileName = phoneProfile.profileName,
            phoneName = session.localDeviceName,
        )
        try {
            HandoffValidation.validateOffer(offer)
        } catch (_: WireFormatException) {
            return false
        }
        phonePending = null
        if (!transport.sendOffer(offer)) {
            mutableState.value = ProfileBindingConsentUiState.Idle
            return false
        }
        phonePending = PhonePending(
            requestId = requestId,
            phoneProfile = phoneProfile,
            peerId = session.authenticatedPeerId,
            sessionToken = session.sessionToken,
            sessionGeneration = session.sessionGeneration,
            startedAtMillis = clockMillis(),
            onApproved = onApproved,
        )
        mutableState.value = ProfileBindingConsentUiState.WaitingForQuote(requestId)
        true
    }

    fun onQuote(quote: ProfileBindingQuote, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            if (role != ProfileConsentRole.PHONE) return false
            val current = phonePending ?: return false
            if (quote.requestId != current.requestId || current.quote != null) return false
            try {
                HandoffValidation.validateQuote(quote)
            } catch (_: WireFormatException) {
                return false
            }
            if (!sessionMatches(current, session)) {
                clearPhoneLocked(session.localProfile?.locked == true)
                return false
            }
            if (!session.isConsentEligible() ||
                session.localProfile?.accountKeyIndex != current.phoneProfile.accountKeyIndex ||
                session.localProfile?.profileName != current.phoneProfile.profileName
            ) {
                clearPhoneLocked(session.localProfile?.locked == true)
                return false
            }
            if (quote.phoneName != session.localDeviceName) return false
            val tvProfile = ProfileSnapshot(quote.tvAccountKeyIndex, quote.tvProfileName, locked = false)
            if (!ProfileBindingBounds.isValidProfile(tvProfile)) return false
            current.quote = quote
            mutableState.value = ProfileBindingConsentUiState.Prompt(
                ProfileConsentPrompt(
                    requestId = current.requestId,
                    phoneProfile = current.phoneProfile.profileName,
                    tvName = quote.tvName,
                    tvProfile = quote.tvProfileName,
                    role = ProfileConsentRole.PHONE,
                ),
            )
            true
        }

    fun onPhoneAllow(requestId: String, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            if (role != ProfileConsentRole.PHONE) return false
            val current = phonePending ?: return false
            if (current.requestId != requestId) return false
            if (!sessionMatches(current, session) ||
                !session.isConsentEligible() ||
                session.localProfile?.accountKeyIndex != current.phoneProfile.accountKeyIndex ||
                session.localProfile?.profileName != current.phoneProfile.profileName
            ) {
                clearPhoneLocked(session.localProfile?.locked == true)
                return false
            }
            val quote = current.quote ?: return false
            if (current.localApproved != null) return false
            val decision = ProfileBindingDecision(
                requestId = requestId,
                approved = true,
                bindingId = quote.bindingId,
            )
            if (!transport.sendDecision(decision)) {
                clearPhoneLocked(false, ProfileBindingConsentUiState.Status(PROFILE_BINDING_SAVE_FAILED, requestId))
                return false
            }
            current.localApproved = decision
            mutableState.value = ProfileBindingConsentUiState.Sending(requestId, quote.tvName)
            val remoteApproved = current.remoteApproved
            if (remoteApproved != null) {
                return finalizePhoneLocked(current, remoteApproved)
            }
            true
        }

    fun onPhoneCancel(requestId: String, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            if (role != ProfileConsentRole.PHONE) return false
            val current = phonePending ?: return false
            if (current.requestId != requestId) return false
            val notify = sessionMatches(current, session) && session.pinned && session.authenticated
            if (notify) {
                transport.sendDecision(ProfileBindingDecision(requestId, approved = false))
            }
            clearPhoneLocked(false, ProfileBindingConsentUiState.Status(BindingConsentText.DECLINED, requestId))
            true
        }

    fun onTvDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean =
        synchronized(lock) {
            if (role != ProfileConsentRole.PHONE) return false
            val current = phonePending ?: return false
            try {
                HandoffValidation.validateDecision(decision)
            } catch (_: WireFormatException) {
                return false
            }
            if (decision.requestId != current.requestId) return false
            val quote = current.quote ?: return false
            if (!sessionMatches(current, session)) {
                clearPhoneLocked(session.localProfile?.locked == true)
                return false
            }
            if (!session.isConsentEligible() ||
                session.localProfile?.accountKeyIndex != current.phoneProfile.accountKeyIndex ||
                session.localProfile?.profileName != current.phoneProfile.profileName
            ) {
                clearPhoneLocked(session.localProfile?.locked == true)
                return false
            }
            if (!decision.approved) {
                clearPhoneLocked(false, ProfileBindingConsentUiState.Status(BindingConsentText.DECLINED, current.requestId))
                return true
            }
            // Verify the approved ack matches the phone-owned quote id, not arbitrary wire data.
            if (decision.bindingId != quote.bindingId) return false
            if (current.remoteApproved != null) return false
            current.remoteApproved = decision
            val localApproved = current.localApproved
            if (localApproved != null) {
                return finalizePhoneLocked(current, decision)
            }
            true
        }

    // ----- Shared local state / lifecycle API -----
    fun onLocalStateChanged(session: ProfileBindingSessionContext?): Boolean {
        val handler = tvHandler
        if (handler != null) return handler.onLocalStateChanged(session)
        return synchronized(lock) {
            val current = phonePending ?: return false
            val keep = session != null &&
                sessionMatches(current, session) &&
                session.isConsentEligible() &&
                session.localProfile?.accountKeyIndex == current.phoneProfile.accountKeyIndex &&
                session.localProfile?.profileName == current.phoneProfile.profileName
            if (keep) return false
            clearPhoneLocked(session?.localProfile?.locked == true)
            true
        }
    }

    fun onSessionDisconnected(): Boolean = onLocalStateChanged(null)

    /** Revokes stored binding when the local profile changed, was deleted, or became locked. */
    fun onLocalProfileChanged(authenticatedPeerId: String, currentProfile: ProfileSnapshot?): Boolean {
        val side = if (role == ProfileConsentRole.TV) ProfileBindingSide.TV else ProfileBindingSide.PHONE
        val removed = store.revokeIfLocalProfileChanged(authenticatedPeerId, side, currentProfile)
        if (role == ProfileConsentRole.TV) {
            tvHandler?.onLocalStateChanged(null)
        } else {
            synchronized(lock) {
                val current = phonePending
                if (current != null && current.peerId == authenticatedPeerId) {
                    clearPhoneLocked(currentProfile?.locked == true)
                }
            }
        }
        return removed
    }

    fun forgetPeer(authenticatedPeerId: String): Boolean {
        val removed = if (role == ProfileConsentRole.TV) {
            tvHandler?.forgetPeer(authenticatedPeerId) ?: false
        } else {
            synchronized(lock) {
                val result = store.forgetPeer(authenticatedPeerId)
                val current = phonePending
                if (current != null && current.peerId == authenticatedPeerId) {
                    clearPhoneLocked(false)
                }
                result
            }
        }
        return removed
    }

    /**
     * Builds the outgoing handoff ref on the phone using the trusted local device id
     * injected in [session] as wire `peerId` (the TV's authenticated phone peer).
     * The phone store itself is keyed by the remote TV peer id; never reuse that key
     * as the wire ref's `peerId`. Returns null unless the stored binding matches the
     * current unlocked phone profile and bound remote TV session.
     */
    fun outgoingHandoffRef(session: ProfileBindingSessionContext): ProfileBindingRef? {
        if (role != ProfileConsentRole.PHONE || !session.isConsentEligible()) return null
        val active = session.localProfile ?: return null
        val stored = store.bindingFor(session.authenticatedPeerId) ?: return null
        if (!ProfileBindingBounds.isValidBinding(stored)) return null
        val matches = stored.peerId == session.authenticatedPeerId &&
            stored.phoneAccountKeyIndex == active.accountKeyIndex &&
            stored.phoneProfileName == active.profileName &&
            !active.locked
        if (!matches) {
            store.revokeIfLocalProfileChanged(session.authenticatedPeerId, ProfileBindingSide.PHONE, active)
            return null
        }
        return ProfileBindingRef(
            peerId = session.localDeviceId,
            phoneAccountKeyIndex = stored.phoneAccountKeyIndex,
            tvAccountKeyIndex = stored.tvAccountKeyIndex,
            bindingId = stored.bindingId,
        )
    }

    /**
     * Reuses an already-approved stored binding for matching id/profile without a prompt.
     * A different/deleted/locked current profile invalidates (deletes) the binding entry.
     * TV always derives its store lookup from the authenticated session peer; the wire
     * ref peer id is only compared, never used to select a store entry.
     */
    fun authorizeExistingHandoff(
        ref: ProfileBindingRef,
        session: ProfileBindingSessionContext,
    ): ProfileGateResult {
        val side = if (role == ProfileConsentRole.TV) ProfileBindingSide.TV else ProfileBindingSide.PHONE
        val stored = store.bindingFor(session.authenticatedPeerId)
        val active = session.localProfile
        if (active == null || active.locked) {
            if (stored != null) {
                store.revokeIfLocalProfileChanged(session.authenticatedPeerId, side, active)
            }
            return ProfileGateResult(ProfileGateOutcome.profile_locked)
        }
        if (!session.isConsentEligible()) {
            return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
        }
        if (role == ProfileConsentRole.TV) {
            val result = ProfileGate.evaluate(ref, stored, active, session.authenticatedPeerId)
            if (result.outcome == ProfileGateOutcome.profile_mismatch) {
                store.revokeIfLocalProfileChanged(session.authenticatedPeerId, side, active)
            }
            return result
        }
        if (stored == null) {
            return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
        }
        val matches = ref.peerId == session.localDeviceId &&
            stored.peerId == session.authenticatedPeerId &&
            ref.phoneAccountKeyIndex == stored.phoneAccountKeyIndex &&
            ref.tvAccountKeyIndex == stored.tvAccountKeyIndex &&
            ref.bindingId == stored.bindingId &&
            active.accountKeyIndex == stored.phoneAccountKeyIndex &&
            active.profileName == stored.phoneProfileName
        if (matches) return ProfileGateResult(ProfileGateOutcome.APPROVED)
        store.revokeIfLocalProfileChanged(session.authenticatedPeerId, side, active)
        return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
    }

    fun checkTimeout(nowMillis: Long = clockMillis()): Boolean {
        val handler = tvHandler
        if (handler != null) {
            val timedOut = handler.checkTimeout(nowMillis)
            if (timedOut) {
                // Handler emits TIMED_OUT through onResult; keep state explicit even without listener.
                if (mutableState.value !is ProfileBindingConsentUiState.Status) {
                    mutableState.value = ProfileBindingConsentUiState.Status(BindingConsentText.TIMED_OUT)
                }
            }
            return timedOut
        }
        return synchronized(lock) {
            val current = phonePending ?: return false
            if (nowMillis - current.startedAtMillis < PROFILE_CONSENT_TIMEOUT_MS) return false
            val notify = current.quote != null
            if (notify) {
                transport.sendDecision(ProfileBindingDecision(current.requestId, approved = false))
            }
            clearPhoneLocked(false, ProfileBindingConsentUiState.Status(BindingConsentText.TIMED_OUT, current.requestId))
            true
        }
    }

    private fun sessionMatches(current: PhonePending, session: ProfileBindingSessionContext): Boolean =
        session.matchesBoundSession(current.peerId, current.sessionToken, current.sessionGeneration)

    private fun finalizePhoneLocked(
        current: PhonePending,
        tvDecision: ProfileBindingDecision,
    ): Boolean {
        if (current.finalized) return false
        val quote = current.quote ?: return false
        val phoneDecision = current.localApproved ?: return false
        if (!tvDecision.approved || tvDecision.bindingId != quote.bindingId) return false
        current.finalized = true
        val tvProfile = ProfileSnapshot(quote.tvAccountKeyIndex, quote.tvProfileName, locked = false)
        val persisted = store.recordApprovedBinding(
            authenticatedPeerId = current.peerId,
            requestId = current.requestId,
            bindingId = quote.bindingId,
            phoneProfile = current.phoneProfile,
            tvProfile = tvProfile,
            phoneDecision = phoneDecision,
            tvDecision = tvDecision,
        )
        phonePending = null
        if (!persisted) {
            mutableState.value = ProfileBindingConsentUiState.Status(
                PROFILE_BINDING_SAVE_FAILED,
                current.requestId,
            )
            return false
        }
        mutableState.value = ProfileBindingConsentUiState.Idle
        // One-shot automatic continuation; repeated decisions find no pending request.
        current.onApproved(current.requestId)
        return true
    }

    private fun clearPhoneLocked(
        locked: Boolean,
        status: ProfileBindingConsentUiState = ProfileBindingConsentUiState.Idle,
    ) {
        phonePending = null
        mutableState.value = if (locked) {
            ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED)
        } else {
            status
        }
    }

    private fun onTvPromptChanged(data: ProfileBindingPromptData?) {
        synchronized(lock) {
            if (role != ProfileConsentRole.TV) return
            if (data == null) {
                val current = mutableState.value
                if (current is ProfileBindingConsentUiState.Prompt) {
                    mutableState.value = ProfileBindingConsentUiState.Idle
                }
                return
            }
            mutableState.value = ProfileBindingConsentUiState.Prompt(
                ProfileConsentPrompt(
                    requestId = data.requestId,
                    phoneProfile = data.phoneProfile,
                    tvName = data.tvName,
                    tvProfile = data.tvProfile,
                    role = ProfileConsentRole.TV,
                ),
            )
        }
    }

    private fun onTvResult(result: ProfileBindingResult) {
        synchronized(lock) {
            if (role != ProfileConsentRole.TV) return
            lastTvOutcomeValue = result.outcome
            mutableState.value = when (result.outcome) {
                ProfileBindingOutcome.APPROVED -> ProfileBindingConsentUiState.Idle
                ProfileBindingOutcome.DECLINED ->
                    ProfileBindingConsentUiState.Status(BindingConsentText.DECLINED, result.requestId)
                ProfileBindingOutcome.PIN_LOCKED ->
                    ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED, result.requestId)
                ProfileBindingOutcome.SAVE_FAILED ->
                    ProfileBindingConsentUiState.Status(PROFILE_BINDING_SAVE_FAILED, result.requestId)
                ProfileBindingOutcome.TIMED_OUT ->
                    ProfileBindingConsentUiState.Status(BindingConsentText.TIMED_OUT, result.requestId)
                ProfileBindingOutcome.NOT_READY,
                ProfileBindingOutcome.MISMATCH -> ProfileBindingConsentUiState.Idle
            }
        }
    }
}
