package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.Serializable

@Serializable
enum class ContinueWatchingResultCode { missing_extension, episode_not_found, resolve_failed }

/** Optional TV->phone request to resolve a missing-extension Continue Watching card. */
@Serializable
data class ContinueWatchingRequest(
    val requestId: String,
    val apiName: String,
    val url: String,
    val name: String,
    val type: WireMediaType,
    val parentId: Int,
    val episodeId: Int,
    val episode: Int,
    val season: Int? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
) {
    override fun toString(): String =
        "ContinueWatchingRequest(requestIdPresent=${requestId.isNotBlank()}, " +
            "apiNamePresent=${apiName.isNotBlank()}, hasUrl=${url.isNotBlank()}, " +
            "hasName=${name.isNotBlank()}, type=$type, hasParentId=${parentId > 0}, " +
            "hasEpisodeId=${episodeId > 0}, hasEpisode=${episode > 0}, " +
            "hasSeason=${season != null}, " +
            "hasPosition=${positionMs > 0L || durationMs > 0L})"
}

@Serializable
data class ContinueWatchingCancel(val requestId: String) {
    override fun toString(): String = "ContinueWatchingCancel(requestIdPresent=${requestId.isNotBlank()})"
}

@Serializable
data class ContinueWatchingResult(val requestId: String, val code: ContinueWatchingResultCode) {
    override fun toString(): String =
        "ContinueWatchingResult(requestIdPresent=${requestId.isNotBlank()}, code=$code)"
}

object ContinueWatchingLimits {
    const val MAX_REQUEST_BODY_UTF8_BYTES = 12_000
    const val MAX_CONTROL_BODY_UTF8_BYTES = 1_024
    const val MAX_NAME_UTF8_BYTES = 256
}

object ContinueWatchingValidation {
    fun validateRequest(value: ContinueWatchingRequest) {
        HandoffValidation.validateOpaqueId("ContinueWatchingRequest.requestId", value.requestId)
        validateName("ContinueWatchingRequest.apiName", value.apiName)
        HandoffValidation.validateUrl("ContinueWatchingRequest.url", value.url)
        validateName("ContinueWatchingRequest.name", value.name)
        if (value.parentId < 0) throw WireFormatException("ContinueWatchingRequest.parentId must be non-negative")
        if (value.episodeId < 0) throw WireFormatException("ContinueWatchingRequest.episodeId must be non-negative")
        if (value.episode < 0) throw WireFormatException("ContinueWatchingRequest.episode must be non-negative")
        if (value.season != null && value.season < 0) {
            throw WireFormatException("ContinueWatchingRequest.season must be non-negative")
        }
        if (value.positionMs < 0L || value.positionMs > PlayerRemoteLimits.MAX_POSITION_MS) {
            throw WireFormatException("ContinueWatchingRequest.positionMs is out of bounds")
        }
        if (value.durationMs < 0L || value.durationMs > PlayerRemoteLimits.MAX_POSITION_MS) {
            throw WireFormatException("ContinueWatchingRequest.durationMs is out of bounds")
        }
    }

    fun validateCancel(value: ContinueWatchingCancel) {
        HandoffValidation.validateOpaqueId("ContinueWatchingCancel.requestId", value.requestId)
    }

    fun validateResult(value: ContinueWatchingResult) {
        HandoffValidation.validateOpaqueId("ContinueWatchingResult.requestId", value.requestId)
    }

    private fun validateName(field: String, value: String) {
        if (value.isBlank()) throw WireFormatException("$field must not be blank")
        if (HandoffValidation.utf8Size(value) > ContinueWatchingLimits.MAX_NAME_UTF8_BYTES) {
            throw WireFormatException("$field exceeds ${ContinueWatchingLimits.MAX_NAME_UTF8_BYTES} bytes")
        }
        if (SharedMediaUrlPolicy.containsForbiddenText(value)) {
            throw WireFormatException("$field contains disallowed characters")
        }
        if (PlayerRemoteText.looksLikeUrl(value)) {
            throw WireFormatException("$field must not contain a URL")
        }
    }
}
