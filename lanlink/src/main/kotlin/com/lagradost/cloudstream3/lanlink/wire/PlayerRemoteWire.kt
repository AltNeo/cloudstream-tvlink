@file:OptIn(ExperimentalSerializationApi::class)

package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * P2 media-bar wire DTOs. They ride the existing authenticated session and carry only
 * opaque ids and bounded display labels: never URLs, headers, account data or provider objects.
 * Older builds ignore the unknown envelope types.
 */
@Serializable
enum class PlayerAction { play, pause, seekTo }

/** Bounded selectable option (source/subtitle/audio/quality) with opaque per-generation id. */
@Serializable
data class PlayerOption(
    val id: Long,
    val label: String,
    val disabledReason: String? = null,
) {
    override fun toString(): String =
        "PlayerOption(idPresent=${id > 0L}, labelLength=${label.length}, disabled=${disabledReason != null})"
}

@Serializable
enum class PlayerOptionGroup { source, subtitles, audio, quality }

/** TV-authoritative system music volume; absent when the TV cannot verify set/readback. */
@Serializable
data class PlayerVolume(
    val min: Int = 0,
    val level: Int,
    val max: Int,
) {
    override fun toString(): String = "PlayerVolume(min=$min, level=$level, max=$max)"
}

/** TV-authoritative player state. Inactive snapshots mean the TV player is closed. */
@Serializable
data class PlayerSnapshot(
    val playerGen: String,
    val seq: Long,
    val active: Boolean,
    val playing: Boolean,
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String? = null,
    val episodeLabel: String? = null,
    val tvName: String? = null,
    val capabilities: List<String> = emptyList(),
    /** Optional bounded inline JPEG thumbnail (base64, no URL); older peers ignore the field. */
    val artworkBase64: String? = null,
    val sourceOptions: List<PlayerOption> = emptyList(),
    val selectedSourceId: Long? = null,
    val subtitleOptions: List<PlayerOption> = emptyList(),
    val selectedSubtitleId: Long? = null,
    val audioOptions: List<PlayerOption> = emptyList(),
    val selectedAudioId: Long? = null,
    val qualityOptions: List<PlayerOption> = emptyList(),
    val selectedQualityId: Long? = null,
    val volume: PlayerVolume? = null,
    /** Optional episode navigation fields; older peers ignore them. */
    val hasPrev: Boolean = false,
    val hasNext: Boolean = false,
    val nextTitle: String? = null,
    val countdownSeconds: Int? = null,
    val findingTitle: String? = null,
    val episodeNotice: String? = null,
    /** True while the TV is prefetching, counting down or finding the next episode. */
    val expectingNext: Boolean = false,
) {
    override fun toString(): String =
        "PlayerSnapshot(playerGenPresent=${playerGen.isNotBlank()}, seq=$seq, active=$active, " +
            "playing=$playing, buffering=$buffering, hasTitle=${title != null}, " +
            "hasEpisode=${episodeLabel != null}, hasTvName=${tvName != null}, " +
            "capabilityCount=${capabilities.size}, hasArtwork=${artworkBase64 != null}, " +
            "options=${sourceOptions.size}/${subtitleOptions.size}/${audioOptions.size}/${qualityOptions.size}, " +
            "hasVolume=${volume != null}, hasPrev=$hasPrev, hasNext=$hasNext, " +
            "hasNextTitle=${nextTitle != null}, hasCountdown=${countdownSeconds != null}, " +
            "hasFinding=${findingTitle != null}, hasNotice=${episodeNotice != null}, " +
            "expectingNext=$expectingNext)"

    /** Clamps media values and cleans optional display labels before use/validation. */
    fun normalized(): PlayerSnapshot {
        val safeDuration = durationMs.coerceIn(0L, PlayerRemoteLimits.MAX_POSITION_MS)
        val maxPosition = if (safeDuration > 0L) safeDuration else PlayerRemoteLimits.MAX_POSITION_MS
        return copy(
            seq = seq.coerceAtLeast(0L),
            positionMs = positionMs.coerceIn(0L, maxPosition),
            durationMs = safeDuration,
            title = title?.let { PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_TITLE_UTF8_BYTES) },
            episodeLabel = episodeLabel?.let {
                PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_EPISODE_UTF8_BYTES)
            },
            tvName = tvName?.let { PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES) },
            nextTitle = nextTitle?.let {
                PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES)
            },
            countdownSeconds = countdownSeconds?.coerceIn(0, PlayerRemoteLimits.MAX_COUNTDOWN_SECONDS),
            findingTitle = findingTitle?.let {
                PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES)
            },
            episodeNotice = episodeNotice?.let {
                PlayerRemoteText.cleanLabel(it, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES)
            },
        )
    }
}

/** Explicit phone command; no toggle and no lease. Dropped when stale or repeated. */
@Serializable
data class PlayerCommand(
    val id: String,
    val playerGen: String,
    val action: PlayerAction,
    val arg: Long? = null,
) {
    override fun toString(): String =
        "PlayerCommand(idPresent=${id.isNotBlank()}, playerGenPresent=${playerGen.isNotBlank()}, " +
            "action=$action, hasArg=${arg != null})"
}

/** B-only option selection envelope; old A builds ignore the unknown message type. */
@Serializable
data class PlayerOptionCommand(
    val id: String,
    val playerGen: String,
    val group: PlayerOptionGroup,
    val optionId: Long,
) {
    override fun toString(): String =
        "PlayerOptionCommand(idPresent=${id.isNotBlank()}, playerGenPresent=${playerGen.isNotBlank()}, " +
            "group=$group, optionIdPresent=${optionId > 0L})"
}

/** C-only system-volume command envelope; older builds ignore the unknown message type. */
@Serializable
data class PlayerVolumeCommand(
    val id: String,
    val playerGen: String,
    val level: Int,
) {
    override fun toString(): String =
        "PlayerVolumeCommand(idPresent=${id.isNotBlank()}, playerGenPresent=${playerGen.isNotBlank()}, " +
            "level=$level)"
}

@Serializable
enum class PlayerEpisodeAction { previous, next, playNow, cancel }

/** 1B episode navigation/countdown command; older builds ignore the unknown message type. */
@Serializable
data class PlayerEpisodeCommand(
    val id: String,
    val playerGen: String,
    val action: PlayerEpisodeAction,
) {
    override fun toString(): String =
        "PlayerEpisodeCommand(idPresent=${id.isNotBlank()}, playerGenPresent=${playerGen.isNotBlank()}, " +
            "action=$action)"
}

/** Explicit size bounds for player messages; optional data is trimmed before options. */
object PlayerRemoteLimits {
    const val MAX_SNAPSHOT_BODY_UTF8_BYTES = 12_000
    const val MAX_COMMAND_BODY_UTF8_BYTES = 1_024
    const val MAX_SOURCE_OPTIONS = 16
    const val MAX_SUBTITLE_OPTIONS = 24
    const val MAX_AUDIO_OPTIONS = 8
    const val MAX_QUALITY_OPTIONS = 8
    const val MAX_OPTION_LABEL_UTF8_BYTES = 128
    const val MAX_OPTION_REASON_UTF8_BYTES = 64
    const val MAX_VOLUME_LEVEL = 255
    const val MAX_ARTWORK_BASE64_CHARS = 8_000
    const val MAX_ARTWORK_IMAGE_BYTES = 5_900
    const val MAX_ARTWORK_DIMENSION_PX = 512
    const val MAX_ARTWORK_PIXELS = 200_000
    const val MAX_POSITION_MS = 31_536_000_000L
    const val MAX_TITLE_UTF8_BYTES = 256
    const val MAX_EPISODE_UTF8_BYTES = 256
    const val MAX_TV_NAME_UTF8_BYTES = 128
    const val MAX_CAPABILITIES = 8
    const val MAX_CAPABILITY_UTF8_BYTES = 32
    const val MAX_PLAYER_GEN_UTF8_BYTES = 128
    const val MAX_COMMAND_ID_UTF8_BYTES = 128
    const val MAX_COUNTDOWN_SECONDS = 10
}

/** Fail-closed validation: names only fields and bounds, never echoes input values. */
object PlayerRemoteValidation {
    fun validateSnapshot(value: PlayerSnapshot) {
        // Display labels and media timing are cleaned/clamped on send and receive; never refuse
        // normal titles, unknown durations, out-of-range positions or negative sequence numbers.
        HandoffValidation.validateOpaqueId(
            "PlayerSnapshot.playerGen",
            value.playerGen,
            errorField = WireField.playerGen,
        )
        if (value.capabilities.size > PlayerRemoteLimits.MAX_CAPABILITIES) {
            throw WireFormatException(
                "PlayerSnapshot.capabilities exceeds 8 entries",
                field = WireField.capabilities,
            )
        }
        val seen = HashSet<String>(value.capabilities.size)
        value.capabilities.forEach { capability ->
            if (!seen.add(capability)) {
                throw WireFormatException(
                    "PlayerSnapshot.capabilities contains a duplicate",
                    field = WireField.capabilities,
                )
            }
            validateCapability("PlayerSnapshot.capabilities", capability)
        }
        value.artworkBase64?.let(::validateArtwork)
        validateOptions(
            "PlayerSnapshot.sourceOptions",
            value.sourceOptions,
            PlayerRemoteLimits.MAX_SOURCE_OPTIONS,
            value.selectedSourceId,
        )
        validateOptions(
            "PlayerSnapshot.subtitleOptions",
            value.subtitleOptions,
            PlayerRemoteLimits.MAX_SUBTITLE_OPTIONS,
            value.selectedSubtitleId,
        )
        validateOptions(
            "PlayerSnapshot.audioOptions",
            value.audioOptions,
            PlayerRemoteLimits.MAX_AUDIO_OPTIONS,
            value.selectedAudioId,
        )
        validateOptions(
            "PlayerSnapshot.qualityOptions",
            value.qualityOptions,
            PlayerRemoteLimits.MAX_QUALITY_OPTIONS,
            value.selectedQualityId,
        )
        value.volume?.let(::validateVolume)
        value.countdownSeconds?.let { countdown ->
            if (countdown !in 0..PlayerRemoteLimits.MAX_COUNTDOWN_SECONDS) {
                throw WireFormatException(
                    "PlayerSnapshot.countdownSeconds is out of bounds",
                    field = WireField.action,
                )
            }
        }
        validateOptionalEpisodeLabel("PlayerSnapshot.nextTitle", value.nextTitle)
        validateOptionalEpisodeLabel("PlayerSnapshot.findingTitle", value.findingTitle)
        validateOptionalEpisodeLabel("PlayerSnapshot.episodeNotice", value.episodeNotice)
    }

    private fun validateOptionalEpisodeLabel(field: String, value: String?) {
        if (value == null) return
        validateLabel(field, value, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES)
    }

    private fun validateVolume(value: PlayerVolume) {
        if (value.min < 0 || value.max <= value.min ||
            value.max > PlayerRemoteLimits.MAX_VOLUME_LEVEL ||
            value.level !in value.min..value.max
        ) {
            throw WireFormatException(
                "PlayerSnapshot.volume is out of bounds",
                field = WireField.volume,
            )
        }
    }

    private fun validateOptions(field: String, options: List<PlayerOption>, max: Int, selectedId: Long?) {
        if (options.size > max) throw WireFormatException("$field exceeds $max entries")
        val ids = HashSet<Long>(options.size)
        for (option in options) {
            if (option.id <= 0L) throw WireFormatException("$field id must be positive")
            if (!ids.add(option.id)) throw WireFormatException("$field contains a duplicate id")
            validateLabel("$field.label", option.label, PlayerRemoteLimits.MAX_OPTION_LABEL_UTF8_BYTES)
            option.disabledReason?.let {
                validateLabel("$field.disabledReason", it, PlayerRemoteLimits.MAX_OPTION_REASON_UTF8_BYTES)
            }
        }
        if (selectedId != null && selectedId !in ids) {
            throw WireFormatException("$field selected id must reference an option")
        }
    }

    private fun validateArtwork(value: String) {
        if (value.isEmpty() || value.length > PlayerRemoteLimits.MAX_ARTWORK_BASE64_CHARS) {
            throw WireFormatException("PlayerSnapshot.artworkBase64 is out of bounds", field = WireField.artworkBase64)
        }
        if (value.length % 4 != 0 || !value.startsWith("/9j/")) {
            throw WireFormatException("PlayerSnapshot.artworkBase64 must be bounded JPEG base64", field = WireField.artworkBase64)
        }
        for (ch in value) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '+' || ch == '/' || ch == '='
            if (!allowed) {
                throw WireFormatException("PlayerSnapshot.artworkBase64 contains disallowed characters", field = WireField.artworkBase64)
            }
        }
    }

    fun validateCommand(value: PlayerCommand) {
        // Missing/extra/out-of-range args are safely ignored or clamped by the TV executor.
        if (value.id.isEmpty() ||
            HandoffValidation.utf8Size(value.id) > PlayerRemoteLimits.MAX_COMMAND_ID_UTF8_BYTES
        ) {
            throw WireFormatException("PlayerCommand.id exceeds 128 bytes", field = WireField.id)
        }
        HandoffValidation.validateOpaqueId("PlayerCommand.id", value.id, errorField = WireField.id)
        HandoffValidation.validateOpaqueId(
            "PlayerCommand.playerGen",
            value.playerGen,
            errorField = WireField.playerGen,
        )
    }

    fun validateOptionCommand(value: PlayerOptionCommand) {
        validateCommandId("PlayerOptionCommand.id", value.id)
        HandoffValidation.validateOpaqueId(
            "PlayerOptionCommand.playerGen",
            value.playerGen,
            errorField = WireField.playerGen,
        )
        if (value.optionId <= 0L) {
            throw WireFormatException("PlayerOptionCommand.optionId must be positive", field = WireField.optionId)
        }
    }

    fun validateVolumeCommand(value: PlayerVolumeCommand) {
        validateCommandId("PlayerVolumeCommand.id", value.id)
        HandoffValidation.validateOpaqueId(
            "PlayerVolumeCommand.playerGen",
            value.playerGen,
            errorField = WireField.playerGen,
        )
        if (value.level !in 0..PlayerRemoteLimits.MAX_VOLUME_LEVEL) {
            throw WireFormatException(
                "PlayerVolumeCommand.level is out of bounds",
                field = WireField.volumeLevel,
            )
        }
    }

    fun validateEpisodeCommand(value: PlayerEpisodeCommand) {
        validateCommandId("PlayerEpisodeCommand.id", value.id)
        HandoffValidation.validateOpaqueId(
            "PlayerEpisodeCommand.playerGen",
            value.playerGen,
            errorField = WireField.playerGen,
        )
    }

    private fun validateCommandId(field: String, value: String) {
        if (value.isEmpty() ||
            HandoffValidation.utf8Size(value) > PlayerRemoteLimits.MAX_COMMAND_ID_UTF8_BYTES
        ) {
            throw WireFormatException("$field exceeds 128 bytes", field = WireField.id)
        }
        HandoffValidation.validateOpaqueId(field, value, errorField = WireField.id)
    }

    private fun validateMediaMs(field: String, value: Long) {
        if (value < 0L || value > PlayerRemoteLimits.MAX_POSITION_MS) {
            throw WireFormatException("$field must be within the media duration bounds")
        }
    }

    private fun validateLabel(field: String, value: String, maxBytes: Int) {
        if (value.isBlank()) throw WireFormatException("$field must not be blank")
        if (HandoffValidation.utf8Size(value) > maxBytes) {
            throw WireFormatException("$field exceeds $maxBytes bytes")
        }
        if (SharedMediaUrlPolicy.containsForbiddenText(value)) {
            throw WireFormatException("$field contains disallowed characters")
        }
        if (PlayerRemoteText.looksLikeUrl(value)) {
            throw WireFormatException("$field must not contain a URL")
        }
    }

    private fun validateCapability(field: String, value: String) {
        if (value.isEmpty() ||
            HandoffValidation.utf8Size(value) > PlayerRemoteLimits.MAX_CAPABILITY_UTF8_BYTES
        ) {
            throw WireFormatException("$field entry is out of bounds", field = WireField.capabilities)
        }
        if (!value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }) {
            throw WireFormatException("$field entry contains disallowed characters", field = WireField.capabilities)
        }
    }
}

/** Seek target clamp against the current TV duration; null when the target itself is invalid. */
object PlayerRemoteSeek {
    fun clamp(targetMs: Long, durationMs: Long): Long? {
        if (targetMs < 0L || targetMs > PlayerRemoteLimits.MAX_POSITION_MS) return null
        if (durationMs <= 0L) return targetMs
        val boundedDuration = durationMs.coerceAtMost(PlayerRemoteLimits.MAX_POSITION_MS)
        return targetMs.coerceAtMost(boundedDuration)
    }
}

/** Pure display-label sanitizer for outbound snapshots; returns null rather than sending a URL. */
object PlayerRemoteText {
    fun cleanLabel(
        raw: String?,
        maxBytes: Int = PlayerRemoteLimits.MAX_TITLE_UTF8_BYTES,
    ): String? {
        if (raw == null || maxBytes <= 0) return null
        val out = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < raw.length) {
            val codePoint = raw.codePointAt(index)
            index += Character.charCount(codePoint)
            if (isForbidden(codePoint)) {
                if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                continue
            }
            val part = String(Character.toChars(codePoint))
            val size = HandoffValidation.utf8Size(part)
            if (bytes + size > maxBytes) break
            out.append(part)
            bytes += size
        }
        val text = out.toString().trim()
        if (text.isEmpty()) return null
        if (looksLikeUrl(text)) return null
        return text.takeUnless { HandoffValidation.utf8Size(it) > maxBytes }
    }

    fun looksLikeUrl(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.contains("://")) return true
        if (trimmed.startsWith("//")) return true
        return trimmed.startsWith("www.", ignoreCase = true)
    }

    private fun isForbidden(codePoint: Int): Boolean {
        if (Character.isISOControl(codePoint)) return true
        return when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt() -> true
            else -> false
        }
    }
}
