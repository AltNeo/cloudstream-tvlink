package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

@Serializable
data class WireEnvelope(
    val v: Int,
    val seq: Long,
    val re: String? = null,
    val t: String,
    val gen: Long? = null,
    val body: JsonElement,
) {
    override fun toString(): String =
        "WireEnvelope(v=$v, seq=$seq, hasRe=${re != null}, typeLength=${t.length}, gen=$gen, " +
            "bodyFields=${(body as? JsonObject)?.size ?: 0})"
}

@Serializable
data class Hello(
    val deviceId: String,
    val name: String,
    val appVersion: String,
    val proto: Int,
    val caps: List<String>,
)

@Serializable
data class Bye(val reason: String)

sealed interface WireMessage {
    data class Known(val envelope: WireEnvelope, val payload: Any) : WireMessage
    data object Ignore : WireMessage
    data class VersionMismatch(val bye: Bye) : WireMessage
}

/** Cause is intentionally dropped so messages/stack text never echo wire values. */
class WireFormatException(
    message: String,
    @Suppress("UNUSED_PARAMETER") cause: Throwable? = null,
    val field: WireField? = null,
) : IllegalArgumentException(message, null)

/** Fixed schema field names for refusal logs; never wire values. */
enum class WireField {
    requestId,
    url,
    apiName,
    displayName,
    parentId,
    episodeId,
    episode,
    season,
    positionMs,
    durationMs,
    playerGen,
    seq,
    title,
    episodeLabel,
    tvName,
    capabilities,
    artworkBase64,
    id,
    action,
    arg,
    optionId,
    volume,
    volumeLevel,
    envelope,
    body,
}

object WireCodec {
    const val ENVELOPE_VERSION = 1
    const val SUPPORTED_PROTOCOL_MAJOR = 1
    /** Tiny ignored-by-old-builds keepalive envelope type (no decoder entry). */
    const val KEEP_ALIVE_TYPE = "KeepAlive"
    const val MAX_HANDOFF_BODY_UTF8_BYTES = HandoffLimits.MAX_HANDOFF_BODY_UTF8_BYTES
    const val MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES = HandoffLimits.MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES

    private const val VERSION_MISMATCH_REASON = "version"

    private val STRICT_RE_TYPES = setOf(
        "Handoff",
        "HandoffStatus",
        "ProfileBindingOffer",
        "ProfileBindingQuote",
        "ProfileBindingDecision",
    )

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * Explicit header registration: only listed envelope `t` values decode to a
     * payload; anything else is ignored as an unknown future type.
     */
    private val messageDecoders: Map<String, (JsonElement) -> Any> = mapOf(
        "Hello" to { body ->
            decodeBody(Hello.serializer(), body, "Hello").also(::validateHello)
        },
        "Bye" to { body ->
            decodeBody(Bye.serializer(), body, "Bye").also(::validateBye)
        },
        "DisplayName" to { body ->
            decodeBody(DisplayName.serializer(), body, "DisplayName")
                .also(HandoffWireRules::validateDisplayName)
        },
        "Handoff" to { body ->
            decodeBody(Handoff.serializer(), body, "Handoff").also(HandoffWireRules::validateHandoff)
        },
        "HandoffStatus" to { body ->
            decodeBody(HandoffStatus.serializer(), body, "HandoffStatus").also(HandoffWireRules::validateStatus)
        },
        "ProfileBindingOffer" to { body ->
            decodeBody(ProfileBindingOffer.serializer(), body, "ProfileBindingOffer")
                .also(HandoffWireRules::validateOffer)
        },
        "ProfileBindingQuote" to { body ->
            decodeBody(ProfileBindingQuote.serializer(), body, "ProfileBindingQuote")
                .also(HandoffWireRules::validateQuote)
        },
        "ProfileBindingDecision" to { body ->
            decodeBody(ProfileBindingDecision.serializer(), body, "ProfileBindingDecision")
                .also(HandoffWireRules::validateDecision)
        },
        "PlayerSnapshot" to { body ->
            decodeBody(PlayerSnapshot.serializer(), body, "PlayerSnapshot")
                .also(PlayerRemoteValidation::validateSnapshot)
        },
        "PlayerCommand" to { body ->
            decodeBody(PlayerCommand.serializer(), body, "PlayerCommand")
                .also(PlayerRemoteValidation::validateCommand)
        },
        "PlayerOptionCommand" to { body ->
            decodeBody(PlayerOptionCommand.serializer(), body, "PlayerOptionCommand")
                .also(PlayerRemoteValidation::validateOptionCommand)
        },
        "PlayerVolumeCommand" to { body ->
            decodeBody(PlayerVolumeCommand.serializer(), body, "PlayerVolumeCommand")
                .also(PlayerRemoteValidation::validateVolumeCommand)
        },
        "PlayerEpisodeCommand" to { body ->
            decodeBody(PlayerEpisodeCommand.serializer(), body, "PlayerEpisodeCommand")
                .also(PlayerRemoteValidation::validateEpisodeCommand)
        },
        "RemoteKey" to { body ->
            decodeBody(RemoteKey.serializer(), body, "RemoteKey").also(RemoteValidation::validateKey)
        },
        "RemoteText" to { body ->
            decodeBody(RemoteText.serializer(), body, "RemoteText").also(RemoteValidation::validateText)
        },
        "RemoteSubmit" to { body ->
            decodeBody(RemoteSubmit.serializer(), body, "RemoteSubmit").also(RemoteValidation::validateSubmit)
        },
        "RemoteStatus" to { body ->
            decodeBody(RemoteStatus.serializer(), body, "RemoteStatus").also(RemoteValidation::validateStatus)
        },
        "ContinueWatchingRequest" to { body ->
            decodeBody(ContinueWatchingRequest.serializer(), body, "ContinueWatchingRequest")
                .also(ContinueWatchingValidation::validateRequest)
        },
        "ContinueWatchingCancel" to { body ->
            decodeBody(ContinueWatchingCancel.serializer(), body, "ContinueWatchingCancel")
                .also(ContinueWatchingValidation::validateCancel)
        },
        "ContinueWatchingResult" to { body ->
            decodeBody(ContinueWatchingResult.serializer(), body, "ContinueWatchingResult")
                .also(ContinueWatchingValidation::validateResult)
        },
        "ProgressClock" to { body ->
            decodeBody(ProgressClock.serializer(), body, "ProgressClock")
                .also(ProgressSyncValidation::validateClock)
        },
        "ProgressSummaryPage" to { body ->
            decodeBody(ProgressSummaryPage.serializer(), body, "ProgressSummaryPage")
                .also(ProgressSyncValidation::validateSummaryPage)
        },
        "ProgressRequestPage" to { body ->
            decodeBody(ProgressRequestPage.serializer(), body, "ProgressRequestPage")
                .also(ProgressSyncValidation::validateRequestPage)
        },
        "ProgressEntryPage" to { body ->
            decodeBody(ProgressEntryPage.serializer(), body, "ProgressEntryPage")
                .also(ProgressSyncValidation::validateEntryPage)
        },
    )

    fun keepAliveEnvelope(sequence: Long): WireEnvelope =
        WireEnvelope(
            v = ENVELOPE_VERSION,
            seq = sequence,
            t = KEEP_ALIVE_TYPE,
            body = JsonObject(emptyMap()),
        ).also(::validateEnvelope)

    fun helloEnvelope(value: Hello, sequence: Long): WireEnvelope {
        validateHello(value)
        return envelope("Hello", sequence, Hello.serializer(), value)
    }

    fun byeEnvelope(value: Bye, sequence: Long): WireEnvelope {
        validateBye(value)
        return envelope("Bye", sequence, Bye.serializer(), value)
    }

    fun displayNameEnvelope(value: DisplayName, sequence: Long): WireEnvelope {
        HandoffWireRules.validateDisplayName(value)
        return envelope("DisplayName", sequence, DisplayName.serializer(), value)
    }

    fun handoffEnvelope(value: Handoff, sequence: Long): WireEnvelope {
        HandoffWireRules.validateHandoff(value)
        return envelope("Handoff", sequence, Handoff.serializer(), value)
    }

    fun handoffStatusEnvelope(value: HandoffStatus, sequence: Long): WireEnvelope {
        HandoffWireRules.validateStatus(value)
        return envelope("HandoffStatus", sequence, HandoffStatus.serializer(), value)
    }

    fun profileBindingOfferEnvelope(value: ProfileBindingOffer, sequence: Long): WireEnvelope {
        HandoffWireRules.validateOffer(value)
        return envelope("ProfileBindingOffer", sequence, ProfileBindingOffer.serializer(), value)
    }

    fun profileBindingQuoteEnvelope(value: ProfileBindingQuote, sequence: Long): WireEnvelope {
        HandoffWireRules.validateQuote(value)
        return envelope("ProfileBindingQuote", sequence, ProfileBindingQuote.serializer(), value)
    }

    fun profileBindingDecisionEnvelope(value: ProfileBindingDecision, sequence: Long): WireEnvelope {
        HandoffWireRules.validateDecision(value)
        return envelope("ProfileBindingDecision", sequence, ProfileBindingDecision.serializer(), value)
    }

    fun playerSnapshotEnvelope(value: PlayerSnapshot, sequence: Long): WireEnvelope {
        PlayerRemoteValidation.validateSnapshot(value)
        val fitted = fitPlayerSnapshot(value)
        return envelope("PlayerSnapshot", sequence, PlayerSnapshot.serializer(), fitted)
    }

    /**
     * Keeps snapshots within the deployed old-build 12k body cap. Optional artwork is trimmed
     * first, then option tails; the selected options and leading Off/Auto rows are preserved.
     */
    private fun fitPlayerSnapshot(value: PlayerSnapshot): PlayerSnapshot {
        val limit = PlayerRemoteLimits.MAX_SNAPSHOT_BODY_UTF8_BYTES
        if (snapshotBodySize(value) <= limit) return value
        var current = if (value.artworkBase64 != null) value.copy(artworkBase64 = null) else value
        if (snapshotBodySize(current) <= limit) return current

        val groups = arrayOf(
            PlayerOptionGroup.source to ArrayList(current.sourceOptions),
            PlayerOptionGroup.subtitles to ArrayList(current.subtitleOptions),
            PlayerOptionGroup.audio to ArrayList(current.audioOptions),
            PlayerOptionGroup.quality to ArrayList(current.qualityOptions),
        )
        val selected = arrayOf<Long?>(
            current.selectedSourceId,
            current.selectedSubtitleId,
            current.selectedAudioId,
            current.selectedQualityId,
        )
        while (snapshotBodySize(current) > limit) {
            var target = -1
            var targetSize = 0
            for (index in groups.indices) {
                val options = groups[index].second
                if (options.size > targetSize && hasRemovableTail(groups[index].first, options, selected[index])) {
                    target = index
                    targetSize = options.size
                }
            }
            if (target < 0) break
            removeLastRemovable(groups[target].first, groups[target].second, selected[target])
            current = current.copy(
                sourceOptions = groups[0].second.toList(),
                subtitleOptions = groups[1].second.toList(),
                audioOptions = groups[2].second.toList(),
                qualityOptions = groups[3].second.toList(),
            )
        }
        return current
    }

    private fun snapshotBodySize(snapshot: PlayerSnapshot): Int {
        val body = json.encodeToJsonElement(PlayerSnapshot.serializer(), snapshot)
        return utf8Size(json.encodeToString(JsonElement.serializer(), body))
    }

    private fun isMandatoryOption(
        group: PlayerOptionGroup,
        index: Int,
        option: PlayerOption,
        selectedId: Long?,
    ): Boolean =
        index == 0 || option.id == selectedId ||
            (group == PlayerOptionGroup.subtitles && option.label == "Off") ||
            (group == PlayerOptionGroup.quality && option.label == "Auto")

    private fun hasRemovableTail(
        group: PlayerOptionGroup,
        options: List<PlayerOption>,
        selectedId: Long?,
    ): Boolean = (options.lastIndex downTo 1).any { !isMandatoryOption(group, it, options[it], selectedId) }

    private fun removeLastRemovable(
        group: PlayerOptionGroup,
        options: MutableList<PlayerOption>,
        selectedId: Long?,
    ) {
        for (index in options.lastIndex downTo 1) {
            if (!isMandatoryOption(group, index, options[index], selectedId)) {
                options.removeAt(index)
                return
            }
        }
    }

    fun playerCommandEnvelope(value: PlayerCommand, sequence: Long): WireEnvelope {
        PlayerRemoteValidation.validateCommand(value)
        return envelope("PlayerCommand", sequence, PlayerCommand.serializer(), value)
    }

    fun playerOptionCommandEnvelope(value: PlayerOptionCommand, sequence: Long): WireEnvelope {
        PlayerRemoteValidation.validateOptionCommand(value)
        return envelope("PlayerOptionCommand", sequence, PlayerOptionCommand.serializer(), value)
    }

    fun playerVolumeCommandEnvelope(value: PlayerVolumeCommand, sequence: Long): WireEnvelope {
        PlayerRemoteValidation.validateVolumeCommand(value)
        return envelope("PlayerVolumeCommand", sequence, PlayerVolumeCommand.serializer(), value)
    }

    fun playerEpisodeCommandEnvelope(value: PlayerEpisodeCommand, sequence: Long): WireEnvelope {
        PlayerRemoteValidation.validateEpisodeCommand(value)
        return envelope("PlayerEpisodeCommand", sequence, PlayerEpisodeCommand.serializer(), value)
    }

    fun remoteKeyEnvelope(value: RemoteKey, sequence: Long): WireEnvelope {
        RemoteValidation.validateKey(value)
        return envelope("RemoteKey", sequence, RemoteKey.serializer(), value)
    }

    fun remoteTextEnvelope(value: RemoteText, sequence: Long): WireEnvelope {
        RemoteValidation.validateText(value)
        return envelope("RemoteText", sequence, RemoteText.serializer(), value)
    }

    fun remoteSubmitEnvelope(value: RemoteSubmit, sequence: Long): WireEnvelope {
        RemoteValidation.validateSubmit(value)
        return envelope("RemoteSubmit", sequence, RemoteSubmit.serializer(), value)
    }

    fun remoteStatusEnvelope(value: RemoteStatus, sequence: Long): WireEnvelope {
        RemoteValidation.validateStatus(value)
        return envelope("RemoteStatus", sequence, RemoteStatus.serializer(), value)
    }

    fun continueWatchingRequestEnvelope(value: ContinueWatchingRequest, sequence: Long): WireEnvelope {
        ContinueWatchingValidation.validateRequest(value)
        return envelope("ContinueWatchingRequest", sequence, ContinueWatchingRequest.serializer(), value)
    }

    fun continueWatchingCancelEnvelope(value: ContinueWatchingCancel, sequence: Long): WireEnvelope {
        ContinueWatchingValidation.validateCancel(value)
        return envelope("ContinueWatchingCancel", sequence, ContinueWatchingCancel.serializer(), value)
    }

    fun continueWatchingResultEnvelope(value: ContinueWatchingResult, sequence: Long): WireEnvelope {
        ContinueWatchingValidation.validateResult(value)
        return envelope("ContinueWatchingResult", sequence, ContinueWatchingResult.serializer(), value)
    }

    fun progressClockEnvelope(value: ProgressClock, sequence: Long): WireEnvelope {
        ProgressSyncValidation.validateClock(value)
        return envelope("ProgressClock", sequence, ProgressClock.serializer(), value)
    }

    fun progressSummaryPageEnvelope(value: ProgressSummaryPage, sequence: Long): WireEnvelope {
        ProgressSyncValidation.validateSummaryPage(value)
        return envelope("ProgressSummaryPage", sequence, ProgressSummaryPage.serializer(), value)
    }

    fun progressRequestPageEnvelope(value: ProgressRequestPage, sequence: Long): WireEnvelope {
        ProgressSyncValidation.validateRequestPage(value)
        return envelope("ProgressRequestPage", sequence, ProgressRequestPage.serializer(), value)
    }

    fun progressEntryPageEnvelope(value: ProgressEntryPage, sequence: Long): WireEnvelope {
        ProgressSyncValidation.validateEntryPage(value)
        return envelope("ProgressEntryPage", sequence, ProgressEntryPage.serializer(), value)
    }

    fun encode(envelope: WireEnvelope): String {
        validateEnvelope(envelope)
        if (envelope.v == ENVELOPE_VERSION) {
            messageDecoders[envelope.t]?.invoke(envelope.body)
        }
        val encoded = try {
            json.encodeToString(WireEnvelope.serializer(), envelope)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid envelope", field = WireField.envelope)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid envelope", field = WireField.envelope)
        }
        if (utf8Size(encoded) > MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES) {
            throw WireFormatException("envelope plaintext exceeds 65519 bytes", field = WireField.envelope)
        }
        return encoded
    }

    fun decode(encoded: String): WireMessage {
        if (utf8Size(encoded) > MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES) {
            throw WireFormatException("envelope plaintext exceeds 65519 bytes", field = WireField.envelope)
        }
        val envelope = try {
            json.decodeFromString(WireEnvelope.serializer(), encoded)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid envelope", field = WireField.envelope)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid envelope", field = WireField.envelope)
        }
        validateEnvelope(envelope)
        if (envelope.v != ENVELOPE_VERSION) {
            return WireMessage.VersionMismatch(Bye(VERSION_MISMATCH_REASON))
        }
        val decoder = messageDecoders[envelope.t] ?: return WireMessage.Ignore
        val payload = decoder(envelope.body)
        if (payload is Hello && payload.proto != SUPPORTED_PROTOCOL_MAJOR) {
            return WireMessage.VersionMismatch(Bye(VERSION_MISMATCH_REASON))
        }
        return WireMessage.Known(envelope, payload)
    }

    private fun <T> envelope(
        type: String,
        sequence: Long,
        serializer: KSerializer<T>,
        value: T,
    ): WireEnvelope {
        val body = try {
            json.encodeToJsonElement(serializer, value)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid $type body", field = WireField.body)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid $type body", field = WireField.body)
        }
        return WireEnvelope(
            v = ENVELOPE_VERSION,
            seq = sequence,
            t = type,
            body = body,
        ).also(::validateEnvelope)
    }

    private fun validateEnvelope(envelope: WireEnvelope) {
        if (envelope.v < 1 || envelope.seq < 0 || envelope.t.isBlank()
            || (envelope.gen != null && envelope.gen < 0) || envelope.body !is JsonObject) {
            throw WireFormatException("invalid envelope fields", field = WireField.envelope)
        }
        if (envelope.t in STRICT_RE_TYPES) {
            envelope.re?.let { HandoffValidation.validateOpaqueId("WireEnvelope.re", it) }
        }
        val bodyLimit = when (envelope.t) {
            "Handoff" -> HandoffLimits.MAX_HANDOFF_BODY_UTF8_BYTES
            "PlayerSnapshot" -> PlayerRemoteLimits.MAX_SNAPSHOT_BODY_UTF8_BYTES
            "PlayerCommand", "PlayerOptionCommand", "PlayerVolumeCommand", "PlayerEpisodeCommand" ->
                PlayerRemoteLimits.MAX_COMMAND_BODY_UTF8_BYTES
            "RemoteKey", "RemoteSubmit" -> RemoteLimits.MAX_KEY_BODY_UTF8_BYTES
            "RemoteText" -> RemoteLimits.MAX_TEXT_BODY_UTF8_BYTES
            "RemoteStatus" -> RemoteLimits.MAX_STATUS_BODY_UTF8_BYTES
            "ContinueWatchingRequest" -> ContinueWatchingLimits.MAX_REQUEST_BODY_UTF8_BYTES
            "ContinueWatchingCancel", "ContinueWatchingResult" -> ContinueWatchingLimits.MAX_CONTROL_BODY_UTF8_BYTES
            "ProgressClock" -> ProgressSyncLimits.MAX_CONTROL_BODY_UTF8_BYTES
            "ProgressSummaryPage", "ProgressRequestPage", "ProgressEntryPage" ->
                ProgressSyncLimits.MAX_BODY_UTF8_BYTES
            else -> null
        }
        if (bodyLimit != null) {
            val bodySize = try {
                utf8Size(json.encodeToString(JsonElement.serializer(), envelope.body))
            } catch (error: SerializationException) {
                throw WireFormatException("invalid ${envelope.t} body", field = WireField.body)
            } catch (error: IllegalArgumentException) {
                throw WireFormatException("invalid ${envelope.t} body", field = WireField.body)
            }
            if (bodySize > bodyLimit) {
                val limitText = if (envelope.t == "Handoff") "60000" else bodyLimit.toString()
                throw WireFormatException("${envelope.t} body exceeds $limitText bytes", field = WireField.body)
            }
        }
    }

    private fun validateHello(value: Hello) {
        if (value.deviceId.isBlank() || value.name.isBlank() || value.appVersion.isBlank()
            || value.proto < 1 || value.caps.any(String::isBlank)) {
            throw WireFormatException("invalid Hello fields")
        }
    }

    private fun validateBye(value: Bye) {
        if (value.reason.isBlank()) throw WireFormatException("invalid Bye fields")
    }

    private fun <T> decodeBody(serializer: KSerializer<T>, body: JsonElement, type: String): T =
        try {
            json.decodeFromJsonElement(serializer, body)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid $type body", field = WireField.body)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid $type body", field = WireField.body)
        }

    private fun utf8Size(value: String): Int = HandoffValidation.utf8Size(value)
}
