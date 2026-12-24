package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure
import com.lagradost.cloudstream3.tvlink.handoff.PhoneActorState
import com.lagradost.cloudstream3.tvlink.handoff.PhoneCantPlay
import com.lagradost.cloudstream3.tvlink.handoff.PhoneCancelled
import com.lagradost.cloudstream3.tvlink.handoff.PhoneConsenting
import com.lagradost.cloudstream3.tvlink.handoff.PhoneConsentSubphase
import com.lagradost.cloudstream3.tvlink.handoff.TvActorState
import com.lagradost.cloudstream3.tvlink.handoff.TvConsenting
import com.lagradost.cloudstream3.tvlink.handoff.TvConsentSubphase
import com.lagradost.cloudstream3.tvlink.handoff.TvEndReason
import com.lagradost.cloudstream3.tvlink.handoff.TvEnded
import com.lagradost.cloudstream3.tvlink.handoff.TvFailed

enum class ProfileConsentRole { PHONE, TV }

internal const val PROFILE_BINDING_SAVE_FAILED = "Couldn't save profile binding"

data class ProfileConsentPrompt(
    val requestId: String,
    val phoneProfile: String,
    val tvName: String,
    val tvProfile: String,
    val role: ProfileConsentRole,
    /** Display-only phone name shown on TV approval; never identity. */
    val phoneName: String = "",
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

/** Pure projection helpers from actor reducer state to existing UI consent words. */
internal fun phoneConsentProjection(
    state: PhoneActorState,
    lastRequestId: String?,
    lastTvName: String,
): ProfileBindingConsentUiState {
    return when (val p = state.phase) {
        is PhoneConsenting -> {
            val req = p.requestId ?: lastRequestId ?: ""
            val q = p.quote
            when {
                p.subphase == PhoneConsentSubphase.PROMPT && q != null -> ProfileBindingConsentUiState.Prompt(
                    ProfileConsentPrompt(
                        requestId = req,
                        phoneProfile = p.op.phoneProfile.profileName,
                        tvName = q.tvName,
                        tvProfile = q.tvProfileName,
                        role = ProfileConsentRole.PHONE,
                        phoneName = q.phoneName,
                    ),
                )
                p.localApproved -> ProfileBindingConsentUiState.Sending(req, lastTvName.ifBlank { q?.tvName ?: "TV" })
                p.requestId == null && p.subphase == PhoneConsentSubphase.NEW_REQUEST_ID -> ProfileBindingConsentUiState.Idle
                else -> ProfileBindingConsentUiState.WaitingForQuote(req)
            }
        }
        is PhoneCantPlay -> when (p.failure) {
            HandoffFailure.CONSENT_TIMEOUT -> ProfileBindingConsentUiState.Status(BindingConsentText.TIMED_OUT, lastRequestId)
            HandoffFailure.PHONE_PROFILE_LOCKED -> ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED, lastRequestId)
            HandoffFailure.PROFILE_MISMATCH -> ProfileBindingConsentUiState.Status(PROFILE_BINDING_SAVE_FAILED, lastRequestId)
            else -> ProfileBindingConsentUiState.Idle
        }
        is PhoneCancelled -> ProfileBindingConsentUiState.Status(BindingConsentText.DECLINED, lastRequestId)
        else -> ProfileBindingConsentUiState.Idle
    }
}

internal fun tvConsentProjection(
    state: TvActorState,
    lastRequestId: String?,
): ProfileBindingConsentUiState {
    return when (val p = state.phase) {
        is TvConsenting -> {
            val req = p.op.requestId
            when (p.subphase) {
                TvConsentSubphase.PERSISTING -> ProfileBindingConsentUiState.Sending(req, p.op.tvName)
                TvConsentSubphase.AWAITING_DECISIONS -> if (p.promptRendered) {
                    ProfileBindingConsentUiState.Prompt(
                        ProfileConsentPrompt(
                            requestId = req,
                            phoneProfile = p.op.phoneProfile.profileName,
                            tvName = p.op.tvName,
                            tvProfile = p.op.tvProfile.profileName,
                            role = ProfileConsentRole.TV,
                            phoneName = p.op.offer.phoneName,
                        ),
                    )
                } else ProfileBindingConsentUiState.WaitingForQuote(req)
                else -> ProfileBindingConsentUiState.WaitingForQuote(req)
            }
        }
        is TvEnded -> when (p.reason) {
            TvEndReason.CONSENT_TIMEOUT -> ProfileBindingConsentUiState.Status(BindingConsentText.TIMED_OUT, lastRequestId)
            TvEndReason.DECLINED -> ProfileBindingConsentUiState.Status(BindingConsentText.DECLINED, lastRequestId)
            TvEndReason.PROFILE_LOCKED -> ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED, lastRequestId)
            else -> ProfileBindingConsentUiState.Idle
        }
        is TvFailed -> when (p.failure) {
            HandoffFailure.PROFILE_LOCKED -> ProfileBindingConsentUiState.Status(BindingConsentText.PIN_LOCKED, lastRequestId)
            HandoffFailure.NOT_READY -> ProfileBindingConsentUiState.Status(PROFILE_BINDING_SAVE_FAILED, lastRequestId)
            else -> ProfileBindingConsentUiState.Idle
        }
        else -> ProfileBindingConsentUiState.Idle
    }
}
