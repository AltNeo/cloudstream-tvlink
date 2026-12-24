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
) {
    override fun toString(): String =
        "PlayerSnapshot(playerGenPresent=${playerGen.isNotBlank()}, seq=$seq, active=$active, " +
            "playing=$playing, buffering=$buffering, hasTitle=${title != null}, " +
            "hasEpisode=${episodeLabel != null}, hasTvName=${tvName != null}, " +
            "capabilityCount=${capabilities.size}, hasArtwork=${artworkBase64 != null})"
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

/** Explicit size bounds for player messages; optional data is trimmed before options. */
object PlayerRemoteLimits {
    const val MAX_SNAPSHOT_BODY_UTF8_BYTES = 12_000
    const val MAX_COMMAND_BODY_UTF8_BYTES = 1_024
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
}

/** Fail-closed validation: names only fields and bounds, never echoes input values. */
object PlayerRemoteValidation {
    fun validateSnapshot(value: PlayerSnapshot) {
        HandoffValidation.validateOpaqueId("PlayerSnapshot.playerGen", value.playerGen)
        if (value.seq < 0L) throw WireFormatException("PlayerSnapshot.seq must be non-negative")
        validateMediaMs("PlayerSnapshot.positionMs", value.positionMs)
        validateMediaMs("PlayerSnapshot.durationMs", value.durationMs)
        value.title?.let {
            validateLabel("PlayerSnapshot.title", it, PlayerRemoteLimits.MAX_TITLE_UTF8_BYTES)
        }
        value.episodeLabel?.let {
            validateLabel("PlayerSnapshot.episodeLabel", it, PlayerRemoteLimits.MAX_EPISODE_UTF8_BYTES)
        }
        value.tvName?.let {
            validateLabel("PlayerSnapshot.tvName", it, PlayerRemoteLimits.MAX_TV_NAME_UTF8_BYTES)
        }
        if (value.capabilities.size > PlayerRemoteLimits.MAX_CAPABILITIES) {
            throw WireFormatException("PlayerSnapshot.capabilities exceeds 8 entries")
        }
        val seen = HashSet<String>(value.capabilities.size)
        value.capabilities.forEach { capability ->
            if (!seen.add(capability)) {
                throw WireFormatException("PlayerSnapshot.capabilities contains a duplicate")
            }
            validateCapability("PlayerSnapshot.capabilities", capability)
        }
        value.artworkBase64?.let(::validateArtwork)
    }

    private fun validateArtwork(value: String) {
        if (value.isEmpty() || value.length > PlayerRemoteLimits.MAX_ARTWORK_BASE64_CHARS) {
            throw WireFormatException("PlayerSnapshot.artworkBase64 is out of bounds")
        }
        if (value.length % 4 != 0 || !value.startsWith("/9j/")) {
            throw WireFormatException("PlayerSnapshot.artworkBase64 must be bounded JPEG base64")
        }
        for (ch in value) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '+' || ch == '/' || ch == '='
            if (!allowed) {
                throw WireFormatException("PlayerSnapshot.artworkBase64 contains disallowed characters")
            }
        }
    }

    fun validateCommand(value: PlayerCommand) {
        if (value.id.isEmpty() ||
            HandoffValidation.utf8Size(value.id) > PlayerRemoteLimits.MAX_COMMAND_ID_UTF8_BYTES
        ) {
            throw WireFormatException("PlayerCommand.id exceeds 128 bytes")
        }
        HandoffValidation.validateOpaqueId("PlayerCommand.id", value.id)
        HandoffValidation.validateOpaqueId("PlayerCommand.playerGen", value.playerGen)
        when (value.action) {
            PlayerAction.play, PlayerAction.pause -> {
                if (value.arg != null) {
                    throw WireFormatException("PlayerCommand.arg must be absent for this action")
                }
            }
            PlayerAction.seekTo -> {
                val arg = value.arg ?: throw WireFormatException("PlayerCommand.arg is required for seekTo")
                validateMediaMs("PlayerCommand.arg", arg)
            }
        }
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
            throw WireFormatException("$field entry is out of bounds")
        }
        if (!value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }) {
            throw WireFormatException("$field entry contains disallowed characters")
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
