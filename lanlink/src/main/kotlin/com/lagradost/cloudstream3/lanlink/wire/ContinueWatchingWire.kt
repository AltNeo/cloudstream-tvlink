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
    /** Optional adjacent-episode direction: +1 next, -1 previous; null = existing exact CW resolve. */
    val direction: Int? = null,
    /** Optional exact neighbor episode id already shown by the TV; opaque/arbitrary int. */
    val neighborEpisodeId: Int? = null,
) {
    override fun toString(): String =
        "ContinueWatchingRequest(requestIdPresent=${requestId.isNotBlank()}, " +
            "apiNamePresent=${apiName.isNotBlank()}, hasUrl=${url.isNotBlank()}, " +
            "hasName=${name.isNotBlank()}, type=$type, hasParentId=${parentId != 0}, " +
            "hasEpisodeId=${episodeId != 0}, hasEpisode=${episode != 0}, " +
            "hasSeason=${season != null}, " +
            "hasPosition=${positionMs != 0L || durationMs != 0L}, hasDirection=${direction != null}, " +
            "hasNeighborId=${neighborEpisodeId != null})"

    /** Clamps receiver-side numeric input to usable bounds; opaque signed IDs stay untouched. */
    fun normalized(): ContinueWatchingRequest {
        val safeDuration = durationMs.coerceIn(0L, PlayerRemoteLimits.MAX_POSITION_MS)
        val maxPosition = if (safeDuration > 0L) safeDuration else PlayerRemoteLimits.MAX_POSITION_MS
        return copy(
            episode = episode.coerceAtLeast(0),
            season = season?.coerceAtLeast(0),
            positionMs = positionMs.coerceIn(0L, maxPosition),
            durationMs = safeDuration,
        )
    }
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
        // Opaque signed hash IDs and display labels are cleaned/clamped by the sender or consumer,
        // never refused here. Only impossible correlation and unsafe metadata text are refused.
        HandoffValidation.validateOpaqueId(
            "ContinueWatchingRequest.requestId",
            value.requestId,
            errorField = WireField.requestId,
        )
        HandoffValidation.validateText(
            "ContinueWatchingRequest.url",
            value.url,
            allowBlank = false,
            maxBytes = HandoffLimits.MAX_URL_UTF8_BYTES,
            errorField = WireField.url,
        )
        value.direction?.let { direction ->
            if (direction != 1 && direction != -1) {
                throw WireFormatException(
                    "ContinueWatchingRequest.direction must be next or previous",
                    field = WireField.action,
                )
            }
        }
    }

    fun validateCancel(value: ContinueWatchingCancel) {
        HandoffValidation.validateOpaqueId(
            "ContinueWatchingCancel.requestId",
            value.requestId,
            errorField = WireField.requestId,
        )
    }

    fun validateResult(value: ContinueWatchingResult) {
        HandoffValidation.validateOpaqueId(
            "ContinueWatchingResult.requestId",
            value.requestId,
            errorField = WireField.requestId,
        )
    }
}
