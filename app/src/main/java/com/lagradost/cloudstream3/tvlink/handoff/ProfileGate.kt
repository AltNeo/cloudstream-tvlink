package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef

internal object ProfileBindingBounds {
    const val MAX_PEER_ID_BYTES = 256
    const val MAX_REQUEST_ID_BYTES = 128
    const val MAX_PROFILE_NAME_BYTES = 256
    const val MAX_REASON_DETAIL_BYTES = 64
    const val MAX_TRACKED_PEERS = 64
    const val MAX_BINDINGS = MAX_TRACKED_PEERS
    const val MAX_TOMBSTONES = MAX_TRACKED_PEERS

    fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    fun hasUnsafeCharacters(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (Character.isISOControl(codePoint)) return true
            when (Character.getType(codePoint)) {
                Character.CONTROL.toInt(),
                Character.FORMAT.toInt(),
                Character.SURROGATE.toInt(),
                Character.LINE_SEPARATOR.toInt(),
                Character.PARAGRAPH_SEPARATOR.toInt() -> return true
            }
            index += Character.charCount(codePoint)
        }
        return false
    }

    fun isValidText(value: String, maxBytes: Int): Boolean =
        value.isNotBlank() &&
            utf8Size(value) <= maxBytes &&
            !hasUnsafeCharacters(value)

    /** Opaque identifiers are bounded printable ASCII (no whitespace/controls/Unicode). */
    fun isValidOpaqueId(value: String, maxBytes: Int): Boolean =
        value.isNotEmpty() &&
            value.length <= maxBytes &&
            value.all { it in '\u0021'..'\u007E' }

    fun isValidProfile(snapshot: ProfileSnapshot): Boolean =
        snapshot.accountKeyIndex >= 0 &&
            !snapshot.locked &&
            isValidText(snapshot.profileName, MAX_PROFILE_NAME_BYTES)

    fun isValidBinding(binding: ProfileBinding): Boolean =
        isValidText(binding.peerId, MAX_PEER_ID_BYTES) &&
            binding.phoneAccountKeyIndex >= 0 &&
            binding.tvAccountKeyIndex >= 0 &&
            binding.bindingGen >= 1 &&
            isValidText(binding.phoneProfileName, MAX_PROFILE_NAME_BYTES) &&
            isValidText(binding.tvProfileName, MAX_PROFILE_NAME_BYTES)

    /**
     * Wire reasonDetail is <=64 UTF-8 bytes with no controls/URL. If the stored
     * display name cannot safely be used verbatim, omit it so the phone falls back
     * to the detail-less mismatch copy instead of emitting an invalid status.
     */
    fun safeReasonDetail(value: String): String? {
        if (!isValidText(value, MAX_REASON_DETAIL_BYTES)) return null
        if (value.contains("://")) return null
        return value
    }
}

/**
 * Explicit account snapshot used for P1 binding. Account indices are device-local,
 * so both the index and the profile name are snapshotted. Profile images are
 * intentionally not part of P1 bindings.
 */
data class ProfileSnapshot(
    val accountKeyIndex: Int,
    val profileName: String,
    val locked: Boolean = false,
) {
    override fun toString(): String =
        "ProfileSnapshot(accountKeyIndex=$accountKeyIndex, " +
            "profileNameLength=${profileName.length}, locked=$locked)"
}

/** Stored, explicitly approved phone/TV profile binding (index + name only). */
data class ProfileBinding(
    val peerId: String,
    val phoneAccountKeyIndex: Int,
    val tvAccountKeyIndex: Int,
    val phoneProfileName: String,
    val tvProfileName: String,
    val bindingGen: Long,
) {
    override fun toString(): String =
        "ProfileBinding(peerPresent=${peerId.isNotBlank()}, " +
            "phoneAccountKeyIndex=$phoneAccountKeyIndex, " +
            "tvAccountKeyIndex=$tvAccountKeyIndex, bindingGen=$bindingGen, " +
            "hasPhoneProfileName=${phoneProfileName.isNotBlank()}, " +
            "hasTvProfileName=${tvProfileName.isNotBlank()})"
}

enum class ProfileBindingSide {
    PHONE,
    TV,
}

enum class ProfileGateOutcome {
    APPROVED,
    profile_locked,
    profile_mismatch,
}

data class ProfileGateResult(
    val outcome: ProfileGateOutcome,
    val reasonDetail: String? = null,
) {
    val approved: Boolean get() = outcome == ProfileGateOutcome.APPROVED

    val detail: String? get() = reasonDetail

    val wireReason: HandoffReason?
        get() = when (outcome) {
            ProfileGateOutcome.APPROVED -> null
            ProfileGateOutcome.profile_locked -> HandoffReason.profile_locked
            ProfileGateOutcome.profile_mismatch -> HandoffReason.profile_mismatch
        }

    override fun toString(): String =
        "ProfileGateResult(outcome=$outcome, hasReasonDetail=${reasonDetail != null})"
}

/**
 * Pure handoff profile gate.
 *
 * Checks the wire ref against the stored binding keyed by the authenticated peer,
 * and checks the receiver's current active profile against the bound TV snapshot.
 * Locked/missing active profiles fail closed as profile_locked; all other mismatches
 * fail closed as profile_mismatch. Mismatch detail is only ever the stored bound TV
 * profile name for the same authenticated peer, and only when it is wire-safe.
 */
object ProfileGate {
    fun evaluate(
        ref: ProfileBindingRef,
        storedBinding: ProfileBinding?,
        activeProfile: ProfileSnapshot?,
        authenticatedPeerId: String,
    ): ProfileGateResult {
        if (activeProfile == null || activeProfile.locked) {
            return ProfileGateResult(ProfileGateOutcome.profile_locked)
        }
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES) ||
            !ProfileBindingBounds.isValidText(ref.peerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)
        ) {
            return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
        }
        if (storedBinding == null || !ProfileBindingBounds.isValidBinding(storedBinding)) {
            return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
        }
        val trustedPeerMatches =
            storedBinding.peerId == authenticatedPeerId && ref.peerId == authenticatedPeerId
        if (!trustedPeerMatches) {
            return ProfileGateResult(ProfileGateOutcome.profile_mismatch)
        }
        val safeDetail = ProfileBindingBounds.safeReasonDetail(storedBinding.tvProfileName)
        if (!ProfileBindingBounds.isValidProfile(activeProfile)) {
            return ProfileGateResult(
                outcome = ProfileGateOutcome.profile_mismatch,
                reasonDetail = safeDetail,
            )
        }
        val matches =
            ref.phoneAccountKeyIndex == storedBinding.phoneAccountKeyIndex &&
                ref.tvAccountKeyIndex == storedBinding.tvAccountKeyIndex &&
                ref.bindingGen == storedBinding.bindingGen &&
                activeProfile.accountKeyIndex == storedBinding.tvAccountKeyIndex &&
                activeProfile.profileName == storedBinding.tvProfileName
        if (matches) {
            return ProfileGateResult(ProfileGateOutcome.APPROVED)
        }
        return ProfileGateResult(
            outcome = ProfileGateOutcome.profile_mismatch,
            reasonDetail = safeDetail,
        )
    }
}
