package com.lagradost.cloudstream3.lanlink.wire

import java.util.Locale

/** P1.2 wire bounds and validation policy. No protocol or crypto behavior lives here. */
object HandoffLimits {
    const val MAX_LINKS = 64
    const val MAX_SUBS = 64
    const val MAX_AUDIO = 16
    const val MAX_HEADERS = 64
    const val MAX_SIBLINGS = 64
    const val MAX_HEADER_NAME_UTF8_BYTES = 32
    const val MAX_HEADER_VALUE_UTF8_BYTES = 4096
    const val MAX_URL_UTF8_BYTES = SharedMediaUrlPolicy.MAX_URL_UTF8_BYTES
    const val MAX_NAME_UTF8_BYTES = 256
    const val MAX_ID_UTF8_BYTES = 128
    const val MAX_PEER_ID_UTF8_BYTES = 256
    const val BINDING_ID_HEX_CHARS = 32
    const val MAX_REASON_DETAIL_UTF8_BYTES = 64
    const val MAX_HANDOFF_BODY_UTF8_BYTES = 60_000
    const val MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES = 65_519
}

/**
 * Fail-closed validation for handoff wire DTOs and envelopes. All errors name
 * only fields and bounds; input values and causes are never included.
 */
object HandoffValidation {
    private val CREDENTIAL_HEADER_NAMES = setOf(
        "cookie",
        "set-cookie",
        "authorization",
        "proxy-authorization",
    )

    fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    fun validateHandoff(value: Handoff) {
        validateOpaqueId("Handoff.id", value.id)
        if (value.leaseGen < 0) {
            throw WireFormatException("Handoff.leaseGen must be non-negative")
        }
        val startPositionMs = value.startPositionMs
        if (startPositionMs != null && startPositionMs < 0) {
            throw WireFormatException("Handoff.startPositionMs must be non-negative")
        }
        validateProfile(value.profile)
        validateHeader(value.header)
        validateEpisode("Handoff.episode", value.episode)
        value.siblings?.let { siblings ->
            if (siblings.size > HandoffLimits.MAX_SIBLINGS) {
                throw WireFormatException("Handoff.siblings exceeds 64 entries")
            }
            siblings.forEachIndexed { index, episode ->
                validateEpisode("Handoff.siblings[$index]", episode)
            }
        }
        if (value.links.size > HandoffLimits.MAX_LINKS) {
            throw WireFormatException("Handoff.links exceeds 64 entries")
        }
        value.links.forEachIndexed { index, link ->
            validateLink("Handoff.links[$index]", link)
        }
        if (value.subs.size > HandoffLimits.MAX_SUBS) {
            throw WireFormatException("Handoff.subs exceeds 64 entries")
        }
        value.subs.forEachIndexed { index, sub ->
            validateSub("Handoff.subs[$index]", sub)
        }
        val preferredLink = value.preferredLink
        if (preferredLink != null && preferredLink !in value.links.indices) {
            throw WireFormatException("Handoff.preferredLink must index a link")
        }
    }

    fun validateStatus(value: HandoffStatus) {
        validateOpaqueId("HandoffStatus.id", value.id)
        if (value.state == HandoffState.REJECTED) {
            if (value.reason == null) {
                throw WireFormatException("HandoffStatus.reason is required when rejected")
            }
        } else if (value.reason != null) {
            throw WireFormatException("HandoffStatus.reason must be absent unless rejected")
        }
        value.reasonDetail?.let { detail ->
            if (value.state != HandoffState.REJECTED || value.reason != HandoffReason.profile_mismatch) {
                throw WireFormatException(
                    "HandoffStatus.reasonDetail is allowed only for rejected profile_mismatch",
                )
            }
            if (detail.isBlank()) {
                throw WireFormatException("HandoffStatus.reasonDetail must not be blank")
            }
            if (utf8Size(detail) > HandoffLimits.MAX_REASON_DETAIL_UTF8_BYTES) {
                throw WireFormatException("HandoffStatus.reasonDetail exceeds 64 bytes")
            }
            if (SharedMediaUrlPolicy.containsForbiddenText(detail)) {
                throw WireFormatException("HandoffStatus.reasonDetail contains disallowed characters")
            }
            if (looksLikeUrl(detail)) {
                throw WireFormatException("HandoffStatus.reasonDetail must be a profile display name")
            }
        }
    }

    fun validateOffer(value: ProfileBindingOffer) {
        validateOpaqueId("ProfileBindingOffer.requestId", value.requestId)
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingOffer.phoneAccountKeyIndex")
        validateName("ProfileBindingOffer.phoneProfileName", value.phoneProfileName)
        validateName("ProfileBindingOffer.phoneName", value.phoneName)
    }

    fun validateQuote(value: ProfileBindingQuote) {
        validateOpaqueId("ProfileBindingQuote.requestId", value.requestId)
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingQuote.tvAccountKeyIndex")
        validateName("ProfileBindingQuote.tvProfileName", value.tvProfileName)
        validateName("ProfileBindingQuote.tvName", value.tvName)
        validateName("ProfileBindingQuote.phoneName", value.phoneName)
        validateBindingId("ProfileBindingQuote.bindingId", value.bindingId)
    }

    fun validateDecision(value: ProfileBindingDecision) {
        validateOpaqueId("ProfileBindingDecision.requestId", value.requestId)
        val bindingId = value.bindingId
        if (value.approved) {
            if (bindingId == null) {
                throw WireFormatException("ProfileBindingDecision.bindingId is required when approved")
            }
            validateBindingId("ProfileBindingDecision.bindingId", bindingId)
        } else if (bindingId != null) {
            throw WireFormatException("ProfileBindingDecision.bindingId must be absent when declined")
        }
    }

    fun isValidBindingId(value: String): Boolean =
        value.length == HandoffLimits.BINDING_ID_HEX_CHARS &&
            value.all { it in '0'..'9' || it in 'a'..'f' }

    fun validateBindingId(field: String, value: String) {
        if (!isValidBindingId(value)) {
            throw WireFormatException("$field must be a 32-character lowercase hex binding id")
        }
    }

    fun validateOpaqueId(field: String, value: String) {
        if (value.isEmpty() || value.length > HandoffLimits.MAX_ID_UTF8_BYTES) {
            throw WireFormatException("$field must be an opaque id of at most 128 bytes")
        }
        for (ch in value) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '.' || ch == '_' || ch == '-'
            if (!allowed) {
                throw WireFormatException("$field must be an opaque id of at most 128 bytes")
            }
        }
    }

    fun validateUrl(field: String, value: String) {
        val violation = SharedMediaUrlPolicy.checkMediaUrl(value) ?: return
        throw WireFormatException("$field ${violationText(violation)}")
    }

    private fun violationText(violation: UrlViolation): String = when (violation) {
        UrlViolation.BLANK -> "must not be blank"
        UrlViolation.TOO_LONG -> "exceeds ${HandoffLimits.MAX_URL_UTF8_BYTES} bytes"
        UrlViolation.DISALLOWED_CHARACTERS -> "contains disallowed characters"
        UrlViolation.UNSUPPORTED_SCHEME -> "must use http or https"
        UrlViolation.INVALID_PORT -> "must have a valid port"
        UrlViolation.LOCAL_HOST -> "must not use a local or loopback host"
        UrlViolation.USERINFO -> "must not contain authority userinfo"
        UrlViolation.INVALID_URL -> "must be a valid http(s) URL"
    }

    fun validateHeaders(field: String, headers: Map<String, String>) {
        if (headers.size > HandoffLimits.MAX_HEADERS) {
            throw WireFormatException("$field exceeds 64 entries")
        }
        val seenNames = HashSet<String>(headers.size)
        for ((name, value) in headers) {
            val normalizedName = name.lowercase(Locale.ROOT)
            if (!seenNames.add(normalizedName)) {
                throw WireFormatException("$field contains duplicate header names")
            }
            if (normalizedName in CREDENTIAL_HEADER_NAMES) {
                throw WireFormatException("$field contains a credential header")
            }
            if (name.isEmpty() ||
                utf8Size(name) > HandoffLimits.MAX_HEADER_NAME_UTF8_BYTES ||
                !isHeaderNameToken(name)
            ) {
                throw WireFormatException("$field has an invalid header name")
            }
            if (utf8Size(value) > HandoffLimits.MAX_HEADER_VALUE_UTF8_BYTES) {
                throw WireFormatException("$field header value exceeds 4096 bytes")
            }
            if (SharedMediaUrlPolicy.containsForbiddenText(value)) {
                throw WireFormatException("$field header value contains disallowed characters")
            }
            if (normalizedName == "referer" || normalizedName == "origin") {
                SharedMediaUrlPolicy.checkReferer(value)?.let {
                    throw WireFormatException("$field $normalizedName header ${violationText(it)}")
                }
            }
        }
    }

    private fun validateProfile(value: ProfileBindingRef) {
        validateText(
            "ProfileBindingRef.peerId",
            value.peerId,
            allowBlank = false,
            maxBytes = HandoffLimits.MAX_PEER_ID_UTF8_BYTES,
        )
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingRef.phoneAccountKeyIndex")
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingRef.tvAccountKeyIndex")
        validateBindingId("ProfileBindingRef.bindingId", value.bindingId)
    }

    private fun validateHeader(value: WireHeader) {
        validateName("WireHeader.apiName", value.apiName)
        validateUrl("WireHeader.url", value.url)
        validateName("WireHeader.name", value.name)
        value.poster?.let { validateUrl("WireHeader.poster", it) }
    }

    private fun validateEpisode(field: String, value: WireEpisode) {
        if (value.episode < 0) throw WireFormatException("$field.episode must be non-negative")
        if (value.index < 0) throw WireFormatException("$field.index must be non-negative")
        if (value.position < 0) throw WireFormatException("$field.position must be non-negative")
        if (value.duration < 0) throw WireFormatException("$field.duration must be non-negative")
        validateName("$field.headerName", value.headerName)
        value.name?.let { validateName("$field.name", it) }
        value.poster?.let { validateUrl("$field.poster", it) }
        validateText("$field.data", value.data, allowBlank = false, maxBytes = HandoffLimits.MAX_URL_UTF8_BYTES)
        validateName("$field.apiName", value.apiName)
    }

    private fun validateLink(field: String, value: WireLink) {
        when (value) {
            is WireLink.Direct -> {
                validateName("$field.name", value.name)
                validateName("$field.source", value.source)
                validateHeaders("$field.headers", value.headers)
                validateReferer("$field.referer", value.referer)
                validateUrl("$field.url", value.url)
                if (value.audio.size > HandoffLimits.MAX_AUDIO) {
                    throw WireFormatException("$field.audio exceeds 16 entries")
                }
                value.audio.forEachIndexed { index, audio ->
                    validateAudio("$field.audio[$index]", audio)
                }
            }
        }
    }

    private fun validateAudio(field: String, value: WireAudio) {
        validateUrl("$field.url", value.url)
        validateHeaders("$field.headers", value.headers)
    }

    private fun validateSub(field: String, value: WireSub) {
        validateUrl("$field.url", value.url)
        validateName("$field.originalName", value.originalName)
        validateText("$field.nameSuffix", value.nameSuffix, allowBlank = true, maxBytes = HandoffLimits.MAX_NAME_UTF8_BYTES)
        validateName("$field.mimeType", value.mimeType)
        value.languageCode?.let { validateName("$field.languageCode", it) }
        validateHeaders("$field.headers", value.headers)
    }

    private fun validateReferer(field: String, value: String) {
        val violation = SharedMediaUrlPolicy.checkReferer(value) ?: return
        throw WireFormatException("$field ${violationText(violation)}")
    }

    private fun validateName(field: String, value: String) {
        validateText(field, value, allowBlank = false, maxBytes = HandoffLimits.MAX_NAME_UTF8_BYTES)
    }

    private fun validateText(field: String, value: String, allowBlank: Boolean, maxBytes: Int) {
        if (value.isEmpty()) {
            if (allowBlank) return
            throw WireFormatException("$field must not be blank")
        }
        if (value.isBlank()) {
            throw WireFormatException("$field must not be blank")
        }
        if (utf8Size(value) > maxBytes) {
            throw WireFormatException("$field exceeds $maxBytes bytes")
        }
        if (SharedMediaUrlPolicy.containsForbiddenText(value)) {
            throw WireFormatException("$field contains disallowed characters")
        }
    }

    private fun requireNonNegative(value: Int, field: String) {
        if (value < 0) throw WireFormatException("$field must be non-negative")
    }

    private fun requirePositive(value: Long, field: String) {
        if (value < 1L) throw WireFormatException("$field must be positive")
    }

    private fun isHeaderNameToken(name: String): Boolean {
        for (ch in name) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch in "!#\$%&'*+-.^_`|~"
            if (!allowed) return false
        }
        return true
    }

    private fun looksLikeUrl(value: String): Boolean {
        if (value.contains("://")) return true
        return value.trimStart().startsWith("//")
    }
}
