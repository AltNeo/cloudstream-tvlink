@file:OptIn(ExperimentalSerializationApi::class)

package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * P1 handoff wire DTOs. These are pure lanlink types; upstream app classes never
 * appear on the wire. All DTOs with URLs, headers, tokens or profile metadata
 * override [toString] to expose only opaque ids, states and counts.
 */

@Serializable
enum class WireLinkType { VIDEO, M3U8, DASH }

/** Mirrors upstream TvType names so the mapper can translate without upstream serializers. */
@Serializable
enum class WireMediaType {
    Movie,
    AnimeMovie,
    TvSeries,
    Cartoon,
    Anime,
    OVA,
    Torrent,
    Documentary,
    AsianDrama,
    Live,
    NSFW,
    Others,
    Music,
    AudioBook,
    CustomMedia,
    Audio,
    Podcast,
    Video,
}

/** Mirrors upstream VideoWatchState names. */
@Serializable
enum class WireWatchState { None, Watched }

@Serializable
enum class HandoffState { RECEIVED, STARTED, REJECTED }

/** Wire enum names are snake_case as required by the handoff contract. */
@Serializable
enum class HandoffReason {
    not_ready,
    profile_locked,
    profile_mismatch,
    unsupported,
    busy,
}

@Serializable
data class WireAudio(
    val url: String,
    val headers: Map<String, String>,
) {
    override fun toString(): String =
        "WireAudio(urlPresent=${url.isNotBlank()}, headerCount=${headers.size})"
}

@Serializable
@JsonClassDiscriminator("kind")
sealed interface WireLink {
    val name: String
    val source: String
    val quality: Int
    val headers: Map<String, String>
    val referer: String

    @Serializable
    @SerialName("Direct")
    data class Direct(
        override val name: String,
        override val source: String,
        override val quality: Int,
        override val headers: Map<String, String>,
        override val referer: String,
        val url: String,
        val type: WireLinkType,
        val audio: List<WireAudio>,
    ) : WireLink {
        override fun toString(): String =
            "WireLink.Direct(type=$type, quality=$quality, audioCount=${audio.size}, " +
                "headerCount=${headers.size}, hasReferer=${referer.isNotBlank()}, " +
                "hasUrl=${url.isNotBlank()})"
    }
}

@Serializable
data class WireSub(
    val url: String,
    val originalName: String,
    val nameSuffix: String,
    val mimeType: String,
    val languageCode: String? = null,
    val headers: Map<String, String>,
) {
    override fun toString(): String =
        "WireSub(mimeTypePresent=${mimeType.isNotBlank()}, hasLanguageCode=${languageCode != null}, " +
            "headerCount=${headers.size}, hasUrl=${url.isNotBlank()})"
}

@Serializable
data class WireHeader(
    val apiName: String,
    val url: String,
    val type: WireMediaType,
    val name: String,
    val poster: String? = null,
    val id: Int,
) {
    override fun toString(): String =
        "WireHeader(id=$id, type=$type, hasPoster=${poster != null}, hasUrl=${url.isNotBlank()})"
}

@Serializable
data class WireEpisode(
    val headerName: String,
    val name: String? = null,
    val poster: String? = null,
    val episode: Int,
    val seasonIndex: Int? = null,
    val season: Int? = null,
    val data: String,
    val apiName: String,
    val id: Int,
    val index: Int,
    val position: Long,
    val duration: Long,
    val isFiller: Boolean? = null,
    val tvType: WireMediaType,
    val parentId: Int,
    val videoWatchState: WireWatchState,
    val totalEpisodeIndex: Int? = null,
    val airDate: Long? = null,
    val runTime: Int? = null,
) {
    override fun toString(): String =
        "WireEpisode(id=$id, index=$index, episode=$episode, seasonIndex=$seasonIndex, " +
            "season=$season, tvType=$tvType, parentId=$parentId, position=$position, " +
            "duration=$duration, hasPoster=${poster != null}, hasName=${name != null}, " +
            "hasData=${data.isNotBlank()}, isFiller=$isFiller)"
}

@Serializable
data class ProfileBindingRef(
    val peerId: String,
    val phoneAccountKeyIndex: Int,
    val tvAccountKeyIndex: Int,
    val bindingGen: Long,
) {
    override fun toString(): String =
        "ProfileBindingRef(peerPresent=${peerId.isNotBlank()}, " +
            "phoneAccountKeyIndex=$phoneAccountKeyIndex, " +
            "tvAccountKeyIndex=$tvAccountKeyIndex, bindingGen=$bindingGen)"
}

@Serializable
data class Handoff(
    val id: String,
    val leaseGen: Long,
    val profile: ProfileBindingRef,
    val header: WireHeader,
    val episode: WireEpisode,
    val siblings: List<WireEpisode>? = null,
    val links: List<WireLink>,
    val subs: List<WireSub>,
    val preferredLink: Int? = null,
    val startPositionMs: Long? = null,
) {
    override fun toString(): String =
        "Handoff(id=$id, leaseGen=$leaseGen, profile=$profile, header=$header, episode=$episode, " +
            "linkCount=${links.size}, subCount=${subs.size}, hasSiblings=${siblings != null}, " +
            "preferredLink=$preferredLink, hasStartPosition=${startPositionMs != null})"
}

@Serializable
data class HandoffStatus(
    val id: String,
    val state: HandoffState,
    val reason: HandoffReason? = null,
    val reasonDetail: String? = null,
) {
    override fun toString(): String =
        "HandoffStatus(id=$id, state=$state, reason=$reason, hasReasonDetail=${reasonDetail != null})"
}

@Serializable
data class ProfileBindingOffer(
    val requestId: String,
    val phoneAccountKeyIndex: Int,
    val phoneProfileName: String,
    val phoneName: String,
) {
    override fun toString(): String =
        "ProfileBindingOffer(requestId=$requestId, phoneAccountKeyIndex=$phoneAccountKeyIndex, " +
            "profileNameLength=${phoneProfileName.length}, phoneNameLength=${phoneName.length})"
}

@Serializable
data class ProfileBindingQuote(
    val requestId: String,
    val tvAccountKeyIndex: Int,
    val tvProfileName: String,
    val tvName: String,
    val phoneName: String,
    val bindingGen: Long,
) {
    override fun toString(): String =
        "ProfileBindingQuote(requestId=$requestId, tvAccountKeyIndex=$tvAccountKeyIndex, " +
            "bindingGen=$bindingGen, profileNameLength=${tvProfileName.length}, " +
            "tvNameLength=${tvName.length}, phoneNameLength=${phoneName.length})"
}

@Serializable
data class ProfileBindingDecision(
    val requestId: String,
    val approved: Boolean,
    val bindingGen: Long? = null,
) {
    override fun toString(): String =
        "ProfileBindingDecision(requestId=$requestId, approved=$approved, " +
            "hasBindingGen=${bindingGen != null})"
}

/**
 * P1.1 structural validation seam. URL/header/count policy is added by P1.2 in
 * HandoffValidation and wired into WireCodec without changing DTO encoding.
 * Error messages carry field and bound names only, never values.
 */
internal object HandoffWireRules {
    const val MAX_REASON_DETAIL_UTF8_BYTES = 64

    fun validateHandoff(value: Handoff) {
        requireNonBlank(value.id, "Handoff.id")
        if (value.leaseGen < 0) {
            throw WireFormatException("Handoff.leaseGen must be non-negative")
        }
        val startPositionMs = value.startPositionMs
        if (startPositionMs != null && startPositionMs < 0) {
            throw WireFormatException("Handoff.startPositionMs must be non-negative")
        }
        validateProfile(value.profile)
        validateHeader(value.header)
        value.links.forEach { validateLink(it) }
        value.subs.forEach { validateSub(it) }
        val preferredLink = value.preferredLink
        if (preferredLink != null && preferredLink !in value.links.indices) {
            throw WireFormatException("Handoff.preferredLink must index a link")
        }
    }

    fun validateStatus(value: HandoffStatus) {
        requireNonBlank(value.id, "HandoffStatus.id")
        if (value.state == HandoffState.REJECTED) {
            if (value.reason == null) {
                throw WireFormatException("HandoffStatus.reason is required when rejected")
            }
        } else if (value.reason != null) {
            throw WireFormatException("HandoffStatus.reason must be absent unless rejected")
        }
        value.reasonDetail?.let { detail ->
            if (detail.isBlank()) {
                throw WireFormatException("HandoffStatus.reasonDetail must not be blank")
            }
            if (utf8Size(detail) > MAX_REASON_DETAIL_UTF8_BYTES) {
                throw WireFormatException("HandoffStatus.reasonDetail exceeds 64 bytes")
            }
            if (detail.any { it.isISOControl() } || detail.contains("://")) {
                throw WireFormatException("HandoffStatus.reasonDetail must be a profile display name")
            }
        }
    }

    fun validateOffer(value: ProfileBindingOffer) {
        requireNonBlank(value.requestId, "ProfileBindingOffer.requestId")
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingOffer.phoneAccountKeyIndex")
    }

    fun validateQuote(value: ProfileBindingQuote) {
        requireNonBlank(value.requestId, "ProfileBindingQuote.requestId")
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingQuote.tvAccountKeyIndex")
        requireNonNegative(value.bindingGen, "ProfileBindingQuote.bindingGen")
    }

    fun validateDecision(value: ProfileBindingDecision) {
        requireNonBlank(value.requestId, "ProfileBindingDecision.requestId")
        val bindingGen = value.bindingGen
        if (value.approved) {
            if (bindingGen == null) {
                throw WireFormatException("ProfileBindingDecision.bindingGen is required when approved")
            }
            requireNonNegative(bindingGen, "ProfileBindingDecision.bindingGen")
        } else if (bindingGen != null) {
            throw WireFormatException("ProfileBindingDecision.bindingGen must be absent when declined")
        }
    }

    private fun validateProfile(value: ProfileBindingRef) {
        requireNonBlank(value.peerId, "ProfileBindingRef.peerId")
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingRef.phoneAccountKeyIndex")
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingRef.tvAccountKeyIndex")
        requireNonNegative(value.bindingGen, "ProfileBindingRef.bindingGen")
    }

    private fun validateHeader(value: WireHeader) {
        requireNonBlank(value.url, "WireHeader.url")
    }

    private fun validateLink(value: WireLink) {
        when (value) {
            is WireLink.Direct -> {
                requireNonBlank(value.url, "WireLink.Direct.url")
                value.audio.forEach { audio ->
                    requireNonBlank(audio.url, "WireAudio.url")
                }
            }
        }
    }

    private fun validateSub(value: WireSub) {
        requireNonBlank(value.url, "WireSub.url")
    }

    private fun requireNonBlank(value: String, field: String) {
        if (value.isBlank()) throw WireFormatException("$field must not be blank")
    }

    private fun requireNonNegative(value: Int, field: String) {
        if (value < 0) throw WireFormatException("$field must be non-negative")
    }

    private fun requireNonNegative(value: Long, field: String) {
        if (value < 0) throw WireFormatException("$field must be non-negative")
    }

    private fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size
}
