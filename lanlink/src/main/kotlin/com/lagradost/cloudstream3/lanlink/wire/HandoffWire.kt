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
    val phoneAccountKeyIndex: Int,
    val tvAccountKeyIndex: Int,
    val bindingId: String,
) {
    override fun toString(): String =
        "ProfileBindingRef(phoneAccountKeyIndex=$phoneAccountKeyIndex, " +
            "tvAccountKeyIndex=$tvAccountKeyIndex, hasBindingId=${bindingId.isNotBlank()})"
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
    /** Optional phone-side CW request correlation; old peers ignore the unknown field. */
    val correlationId: String? = null,
) {
    override fun toString(): String =
        "Handoff(id=$id, leaseGen=$leaseGen, profile=$profile, header=$header, episode=$episode, " +
            "linkCount=${links.size}, subCount=${subs.size}, hasSiblings=${siblings != null}, " +
            "preferredLink=$preferredLink, hasStartPosition=${startPositionMs != null}, " +
            "hasCorrelation=${correlationId != null})"
}

/** Optional authenticated phone display name. Never an identity; ignored by older peers. */
@Serializable
data class DisplayName(
    val name: String,
) {
    override fun toString(): String = "DisplayName(nameLength=${name.length})"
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
    val bindingId: String,
) {
    override fun toString(): String =
        "ProfileBindingQuote(requestId=$requestId, tvAccountKeyIndex=$tvAccountKeyIndex, " +
            "hasBindingId=${bindingId.isNotBlank()}, profileNameLength=${tvProfileName.length}, " +
            "tvNameLength=${tvName.length}, phoneNameLength=${phoneName.length})"
}

@Serializable
data class ProfileBindingDecision(
    val requestId: String,
    val approved: Boolean,
    val bindingId: String? = null,
) {
    override fun toString(): String =
        "ProfileBindingDecision(requestId=$requestId, approved=$approved, " +
            "hasBindingId=${bindingId != null})"
}

/**
 * P1.1 validation seam retained for codec call sites. Policy lives in
 * [HandoffValidation] and is delegated here without changing DTO encoding.
 */
internal object HandoffWireRules {
    const val MAX_REASON_DETAIL_UTF8_BYTES = HandoffLimits.MAX_REASON_DETAIL_UTF8_BYTES

    fun validateHandoff(value: Handoff) = HandoffValidation.validateHandoff(value)

    fun validateDisplayName(value: DisplayName) = HandoffValidation.validateDisplayName(value)

    fun validateStatus(value: HandoffStatus) = HandoffValidation.validateStatus(value)

    fun validateOffer(value: ProfileBindingOffer) = HandoffValidation.validateOffer(value)

    fun validateQuote(value: ProfileBindingQuote) = HandoffValidation.validateQuote(value)

    fun validateDecision(value: ProfileBindingDecision) = HandoffValidation.validateDecision(value)
}
