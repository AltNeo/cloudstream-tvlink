package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffWireTest {
    @Test
    fun handoff_round_trip_direct_subs_headers() {
        val handoff = sampleHandoff()
        val envelope = WireCodec.handoffEnvelope(handoff, sequence = 11)
        val encoded = WireCodec.encode(envelope)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= WireCodec.MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES)

        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        assertEquals("Handoff", decoded.envelope.t)
        assertEquals(handoff, decoded.payload)
        val payload = decoded.payload as Handoff
        assertEquals(handoff.header, payload.header)
        assertEquals(handoff.episode, payload.episode)
        assertEquals(handoff.profile, payload.profile)
        assertEquals(
            mapOf("X-Metadata" to "kept-header", "User-Agent" to "TVLinkTest/1.0"),
            payload.links[0].headers,
        )
        assertEquals("https://media.example/page", payload.links[0].referer)
        assertEquals(mapOf("X-Audio" to "audio-header"), (payload.links[0] as WireLink.Direct).audio[0].headers)
        assertEquals(mapOf("X-Sub" to "sub-header"), payload.subs[0].headers)
        assertEquals("https://media.example/subs/en.vtt?token=sub-token", payload.subs[0].url)
        assertEquals(listOf(WireLinkType.VIDEO, WireLinkType.M3U8, WireLinkType.DASH), payload.links.map {
            (it as WireLink.Direct).type
        })
        assertEquals(1, payload.preferredLink)
        assertEquals(123_456L, payload.startPositionMs)

        // Unknown JSON keys are ignored at envelope, body and nested polymorphic levels.
        val parsed = Json.parseToJsonElement(encoded) as JsonObject
        val body = parsed["body"] as JsonObject
        val links = body["links"] as JsonArray
        val firstLink = links[0] as JsonObject
        val linksWithUnknown = JsonArray(
            listOf<JsonElement>(JsonObject(firstLink + ("futureLinkField" to JsonPrimitive("ignored")))) +
                links.drop(1),
        )
        val bodyWithUnknown = JsonObject(
            body + ("futureBodyField" to JsonPrimitive("ignored")) + ("links" to linksWithUnknown),
        )
        val envelopeWithUnknown = JsonObject(
            parsed + ("futureEnvelopeField" to JsonPrimitive("ignored")) + ("body" to bodyWithUnknown),
        )
        val decodedUnknown = WireCodec.decode(envelopeWithUnknown.toString()) as WireMessage.Known
        assertEquals(handoff, decodedUnknown.payload)

        // Existing Hello/Bye envelopes stay unchanged and unknown envelope types are ignored.
        val hello = Hello("device", "Living Room TV", "1.0", 1, listOf("handoff.direct"))
        val helloEnvelope = WireCodec.helloEnvelope(hello, 7)
        assertEquals("Hello", helloEnvelope.t)
        assertEquals(hello, (WireCodec.decode(WireCodec.encode(helloEnvelope)) as WireMessage.Known).payload)
        val bye = Bye("closed")
        val byeEnvelope = WireCodec.byeEnvelope(bye, 8)
        assertEquals("Bye", byeEnvelope.t)
        assertEquals(bye, (WireCodec.decode(WireCodec.encode(byeEnvelope)) as WireMessage.Known).payload)
        assertEquals(
            WireMessage.Ignore,
            WireCodec.decode(
                WireCodec.encode(WireEnvelope(1, 1, t = "FutureType", body = JsonObject(emptyMap()))),
            ),
        )
    }

    @Test
    fun handoff_status_round_trip_and_reasons() {
        for (state in listOf(HandoffState.RECEIVED, HandoffState.STARTED)) {
            val status = HandoffStatus(id = "status-$state", state = state)
            val decoded = (WireCodec.decode(
                WireCodec.encode(WireCodec.handoffStatusEnvelope(status, 12)),
            ) as WireMessage.Known).payload as HandoffStatus
            assertEquals(status, decoded)
            assertNull(decoded.reason)
        }

        for (reason in HandoffReason.entries) {
            val status = HandoffStatus(
                id = "status-rejected",
                state = HandoffState.REJECTED,
                reason = reason,
                reasonDetail = if (reason == HandoffReason.profile_mismatch) "Living Room" else null,
            )
            val encoded = WireCodec.encode(WireCodec.handoffStatusEnvelope(status, 13))
            assertTrue(encoded.contains("\"reason\":\"${reason.name}\""))
            val decoded = (WireCodec.decode(encoded) as WireMessage.Known).payload as HandoffStatus
            assertEquals(status, decoded)
            assertEquals(reason, decoded.reason)
        }
        assertEquals(
            listOf("not_ready", "profile_locked", "profile_mismatch", "unsupported", "busy"),
            HandoffReason.entries.map { it.name },
        )

        // No reason unless rejected.
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(
                HandoffStatus(id = "s1", state = HandoffState.STARTED, reason = HandoffReason.busy),
                14,
            )
        }
        assertThrowsWireFormat {
            WireCodec.decode(
                """{"v":1,"seq":1,"t":"HandoffStatus","body":{"id":"s1","state":"RECEIVED","reason":"busy"}}""",
            )
        }

        // Reject missing reason when rejected.
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(
                HandoffStatus(id = "s1", state = HandoffState.REJECTED),
                15,
            )
        }
        assertThrowsWireFormat {
            WireCodec.decode(
                """{"v":1,"seq":1,"t":"HandoffStatus","body":{"id":"s1","state":"REJECTED"}}""",
            )
        }

        // reasonDetail is bounded to 64 UTF-8 bytes consistently.
        val exactly64Bytes = "é".repeat(32)
        assertEquals(64, exactly64Bytes.toByteArray(Charsets.UTF_8).size)
        val accepted = HandoffStatus(
            id = "s2",
            state = HandoffState.REJECTED,
            reason = HandoffReason.profile_mismatch,
            reasonDetail = exactly64Bytes,
        )
        assertEquals(
            accepted,
            (WireCodec.decode(
                WireCodec.encode(WireCodec.handoffStatusEnvelope(accepted, 16)),
            ) as WireMessage.Known).payload,
        )
        val over64Bytes = exactly64Bytes + "a"
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(
                HandoffStatus(
                    id = "s3",
                    state = HandoffState.REJECTED,
                    reason = HandoffReason.profile_mismatch,
                    reasonDetail = over64Bytes,
                ),
                17,
            )
        }
    }

    @Test
    fun binding_offer_quote_decision_round_trip() {
        val offer = ProfileBindingOffer(
            requestId = "request-1",
            phoneAccountKeyIndex = 1,
            phoneProfileName = "Phone Profile",
            phoneName = "Pixel 9",
        )
        val offerEnvelope = WireCodec.profileBindingOfferEnvelope(offer, 20)
        assertEquals(
            setOf("requestId", "phoneAccountKeyIndex", "phoneProfileName", "phoneName"),
            (offerEnvelope.body as JsonObject).keys,
        )
        assertEquals(
            offer,
            (WireCodec.decode(WireCodec.encode(offerEnvelope)) as WireMessage.Known).payload,
        )

        val bindingId = "0123456789abcdef0123456789abcdef"
        val quote = ProfileBindingQuote(
            requestId = "request-1",
            tvAccountKeyIndex = 2,
            tvProfileName = "Living Room",
            tvName = "Living Room TV",
            phoneName = "Pixel 9",
            bindingId = bindingId,
        )
        val quoteEnvelope = WireCodec.profileBindingQuoteEnvelope(quote, 21)
        assertEquals(
            setOf(
                "requestId", "tvAccountKeyIndex", "tvProfileName", "tvName", "phoneName", "bindingId",
            ),
            (quoteEnvelope.body as JsonObject).keys,
        )
        assertEquals(
            quote,
            (WireCodec.decode(WireCodec.encode(quoteEnvelope)) as WireMessage.Known).payload,
        )

        val approved = ProfileBindingDecision(requestId = "request-1", approved = true, bindingId = bindingId)
        val approvedEnvelope = WireCodec.profileBindingDecisionEnvelope(approved, 22)
        assertEquals(
            approved,
            (WireCodec.decode(WireCodec.encode(approvedEnvelope)) as WireMessage.Known).payload,
        )

        val declined = ProfileBindingDecision(requestId = "request-1", approved = false, bindingId = null)
        val declinedEnvelope = WireCodec.profileBindingDecisionEnvelope(declined, 23)
        assertEquals(setOf("requestId", "approved"), (declinedEnvelope.body as JsonObject).keys)
        assertEquals(
            declined,
            (WireCodec.decode(WireCodec.encode(declinedEnvelope)) as WireMessage.Known).payload,
        )

        // Consent DTOs carry names/indices only, never profile images.
        val allKeys = listOf(offerEnvelope, quoteEnvelope, approvedEnvelope, declinedEnvelope)
            .flatMap { (it.body as JsonObject).keys }
        assertTrue(allKeys.none { it.contains("image", ignoreCase = true) })
    }

    @Test
    fun handoff_rejects_missing_or_bad_fields() {
        // Missing required envelope/body/nested fields and wrong JSON types.
        assertThrowsWireFormat {
            WireCodec.decode("""{"v":1,"seq":1,"t":"Hello"}""")
        }
        assertThrowsWireFormat {
            WireCodec.decode("""{"v":1,"seq":1,"t":"Handoff","body":{"id":"handoff-1"}}""")
        }
        val parsed = Json.parseToJsonElement(
            WireCodec.encode(WireCodec.handoffEnvelope(sampleHandoff(), 30)),
        ) as JsonObject
        val body = parsed["body"] as JsonObject
        val links = body["links"] as JsonArray
        val firstLinkWithoutUrl = JsonObject((links[0] as JsonObject) - "url")
        val bodyMissingLinkUrl = JsonObject(
            body + ("links" to JsonArray(listOf<JsonElement>(firstLinkWithoutUrl) + links.drop(1))),
        )
        val envelopeMissingLinkUrl = JsonObject(parsed + ("body" to bodyMissingLinkUrl))
        assertThrowsWireFormat {
            WireCodec.decode(envelopeMissingLinkUrl.toString())
        }
        val wrongTypeBody = JsonObject(body + ("leaseGen" to JsonPrimitive("not-a-number")))
        val wrongTypeEnvelope = JsonObject(parsed + ("body" to wrongTypeBody))
        assertThrowsWireFormat {
            WireCodec.decode(wrongTypeEnvelope.toString())
        }

        // Invalid profile/decision/preferred-link contract fields.
        assertThrowsWireFormat {
            WireCodec.handoffEnvelope(
                sampleHandoff().copy(profile = sampleHandoff().profile.copy(bindingId = "NOT-A-BINDING-ID")),
                31,
            )
        }
        assertThrowsWireFormat {
            WireCodec.handoffEnvelope(sampleHandoff().copy(preferredLink = 99), 32)
        }
        assertThrowsWireFormat {
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision(requestId = "request-1", approved = true, bindingId = null),
                33,
            )
        }
        assertThrowsWireFormat {
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision(requestId = "request-1", approved = false, bindingId = "0123456789abcdef0123456789abcdef"),
                34,
            )
        }

        // Body budget <= 60_000 UTF-8 bytes and envelope plaintext <= 65_519 bytes.
        val sample = sampleHandoff()
        val largeLink = (sample.links[0] as WireLink.Direct).copy(
            url = "https://media.example/" + "a".repeat(7_000),
        )
        val hugeHandoff = sample.copy(links = List(9) { largeLink }, preferredLink = 0)
        val bodyError = assertThrowsWireFormat { WireCodec.handoffEnvelope(hugeHandoff, 35) }
        assertTrue(bodyError.message!!.contains("60000"))
        val hugeEnvelope = WireEnvelope(
            v = 1,
            seq = 1,
            t = "FutureType",
            body = JsonObject(mapOf("padding" to JsonPrimitive("b".repeat(65_500)))),
        )
        val envelopeError = assertThrowsWireFormat { WireCodec.encode(hugeEnvelope) }
        assertTrue(envelopeError.message!!.contains("65519"))
        assertThrowsWireFormat { WireCodec.decode("c".repeat(65_520)) }
        assertThrowsWireFormat {
            WireCodec.encode(
                WireEnvelope(1, 1, t = "Hello", body = JsonObject(mapOf("future" to JsonPrimitive("x")))),
            )
        }
    }

    @Test
    fun handoff_dto_tostring_redacts_urls_headers_and_tokens() {
        val secretUrl = "https://media.example/secret-path?token=secret-token-value"
        val secretHeader = "Bearer secret-header-value"
        val secretCookie = "session=secret-cookie-value"
        val secretPoster = "https://media.example/secret-poster?token=secret-poster-value"
        val secretData = "secret-data-value"
        val secretProfile = "Secret Profile Name"
        val secretPhone = "Secret Phone Name"
        val secretTv = "Secret TV Name"
        val secretDetail = "Secret Reason Detail"

        val audio = WireAudio(secretUrl, mapOf("Authorization" to secretHeader))
        val link = WireLink.Direct(
            name = "Secret Link Name",
            source = "Secret Source",
            quality = 1080,
            headers = mapOf("Cookie" to secretCookie, "Authorization" to secretHeader),
            referer = secretUrl,
            url = secretUrl,
            type = WireLinkType.M3U8,
            audio = listOf(audio),
        )
        val sub = WireSub(
            url = secretUrl,
            originalName = "Secret Subtitle",
            nameSuffix = "Secret Suffix",
            mimeType = "text/vtt",
            languageCode = "en",
            headers = mapOf("Cookie" to secretCookie),
        )
        val header = WireHeader(
            apiName = "SecretApi",
            url = secretUrl,
            type = WireMediaType.Movie,
            name = secretProfile,
            poster = secretPoster,
            id = 7,
        )
        val episode = WireEpisode(
            headerName = "Secret Header Name",
            name = "Secret Episode Name",
            poster = secretPoster,
            episode = 1,
            seasonIndex = 0,
            season = 1,
            data = secretData,
            apiName = "SecretApi",
            id = 9,
            index = 2,
            position = 1000L,
            duration = 2000L,
            isFiller = false,
            tvType = WireMediaType.TvSeries,
            parentId = 7,
            videoWatchState = WireWatchState.Watched,
        )
        val profile = ProfileBindingRef("peer-opaque", 1, 2, "0123456789abcdef0123456789abcdef")
        val handoff = Handoff(
            id = "handoff-opaque",
            leaseGen = 0,
            profile = profile,
            header = header,
            episode = episode,
            links = listOf(link),
            subs = listOf(sub),
            preferredLink = 0,
            startPositionMs = 500L,
        )
        val status = HandoffStatus(
            id = "status-opaque",
            state = HandoffState.REJECTED,
            reason = HandoffReason.profile_mismatch,
            reasonDetail = secretDetail,
        )
        val offer = ProfileBindingOffer("request-opaque", 1, secretProfile, secretPhone)
        val quote = ProfileBindingQuote("request-opaque", 2, secretProfile, secretTv, secretPhone, "0123456789abcdef0123456789abcdef")
        val decision = ProfileBindingDecision("request-opaque", approved = true, bindingId = "0123456789abcdef0123456789abcdef")
        val envelope = WireEnvelope(
            v = 1,
            seq = 1,
            re = "peer-opaque",
            t = "Handoff",
            body = JsonObject(mapOf("url" to JsonPrimitive(secretUrl), "headers" to JsonPrimitive(secretHeader))),
        )

        val rendered = listOf(
            audio.toString(), link.toString(), sub.toString(), header.toString(), episode.toString(),
            profile.toString(), handoff.toString(), status.toString(), offer.toString(), quote.toString(),
            decision.toString(), envelope.toString(),
        )
        val secrets = listOf(
            secretUrl, "secret-token-value", secretHeader, "secret-header-value", secretCookie,
            secretPoster, secretData, secretProfile, secretPhone, secretTv, secretDetail,
            "Secret Link Name", "Secret Source", "SecretApi",
            "0123456789abcdef0123456789abcdef",
        )
        for (text in rendered) {
            for (secret in secrets) {
                assertFalse("rendered DTO leaked a sensitive value", text.contains(secret))
            }
        }
        assertTrue(handoff.toString().contains("handoff-opaque"))
        assertTrue(handoff.toString().contains("linkCount=1"))
        assertTrue(status.toString().contains("REJECTED"))

        // Sanitized codec exceptions never echo body values or secrets.
        val malformedWithSecret = """
            {"v":1,"seq":1,"t":"Handoff","body":{"id":"h1","url":"$secretUrl",
            "header":{"apiName":"SecretApi","url":"$secretUrl","type":"Movie","name":"$secretProfile",
            "id":7},"headers":{"Authorization":"$secretHeader"}}}
        """.trimIndent()
        val decodeError = assertThrowsWireFormat { WireCodec.decode(malformedWithSecret) }
        assertNoSecret(decodeError.toString(), secrets)
        assertNoSecret(decodeError.message ?: "", secrets)

        val encodeError = assertThrowsWireFormat {
            WireCodec.handoffEnvelope(
                sampleHandoff().copy(preferredLink = 99, header = header),
                40,
            )
        }
        assertNoSecret(encodeError.toString(), secrets)
        assertNoSecret(encodeError.message ?: "", secrets)
    }

    private fun assertNoSecret(text: String, secrets: List<String>) {
        for (secret in secrets) {
            assertFalse("error leaked a sensitive value", text.contains(secret))
        }
    }

    private fun assertThrowsWireFormat(block: () -> Unit): WireFormatException {
        try {
            block()
        } catch (error: WireFormatException) {
            assertTrue(error.message?.isNotBlank() == true)
            assertEquals(null, error.cause)
            return error
        }
        throw AssertionError("expected WireFormatException")
    }

    private fun sampleHandoff(): Handoff = Handoff(
        id = "handoff-1",
        leaseGen = 0,
        profile = ProfileBindingRef(
            peerId = "peer-1",
            phoneAccountKeyIndex = 1,
            tvAccountKeyIndex = 2,
            bindingId = "0123456789abcdef0123456789abcdef",
        ),
        header = WireHeader(
            apiName = "TestApi",
            url = "https://media.example/show?token=header-token",
            type = WireMediaType.TvSeries,
            name = "Example Show",
            poster = "https://media.example/poster/show.png?token=poster-token",
            id = 77,
        ),
        episode = WireEpisode(
            headerName = "Pilot",
            name = "Episode 1",
            poster = "https://media.example/poster/ep1.png?token=poster-token",
            episode = 1,
            seasonIndex = 0,
            season = 1,
            data = "https://media.example/episode/data?token=data-token",
            apiName = "TestApi",
            id = 4242,
            index = 1,
            position = 123_456L,
            duration = 1_500_000L,
            isFiller = false,
            tvType = WireMediaType.TvSeries,
            parentId = 77,
            videoWatchState = WireWatchState.Watched,
            totalEpisodeIndex = 1,
            airDate = 1_700_000_000_000L,
            runTime = 24,
        ),
        siblings = null,
        links = listOf(
            WireLink.Direct(
                name = "Direct 1080p",
                source = "TestSource",
                quality = 1080,
                headers = mapOf(
                    "X-Metadata" to "kept-header",
                    "User-Agent" to "TVLinkTest/1.0",
                ),
                referer = "https://media.example/page",
                url = "https://media.example/video/token-video",
                type = WireLinkType.VIDEO,
                audio = listOf(
                    WireAudio(
                        url = "https://media.example/audio/token-audio",
                        headers = mapOf("X-Audio" to "audio-header"),
                    ),
                ),
            ),
            WireLink.Direct(
                name = "HLS 720p",
                source = "TestSource",
                quality = 720,
                headers = emptyMap(),
                referer = "",
                url = "https://media.example/live/token-index.m3u8",
                type = WireLinkType.M3U8,
                audio = emptyList(),
            ),
            WireLink.Direct(
                name = "DASH 480p",
                source = "TestSource",
                quality = 480,
                headers = emptyMap(),
                referer = "",
                url = "https://media.example/live/token-manifest.mpd",
                type = WireLinkType.DASH,
                audio = emptyList(),
            ),
        ),
        subs = listOf(
            WireSub(
                url = "https://media.example/subs/en.vtt?token=sub-token",
                originalName = "English",
                nameSuffix = "EN",
                mimeType = "text/vtt",
                languageCode = "en",
                headers = mapOf("X-Sub" to "sub-header"),
            ),
        ),
        preferredLink = 1,
        startPositionMs = 123_456L,
    )
}
