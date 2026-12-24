package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffValidationTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun handoff_rejects_unplayable_urls_and_accepts_headers() {
        val sample = sampleHandoff()
        val link = sample.links[0] as WireLink.Direct
        val badUrls = listOf(
            "ftp://media.example/video",
            "file:///etc/passwd",
            "content://media/external/video/1",
            "javascript:alert(1)",
            "https://user:pass@media.example/video",
            "https://user@media.example/video",
            "https://@media.example/video",
            "https://media.example/video\r\nX-Injected: yes",
            "https://media.example/vi\ndeo",
            "https://media.example/vi\u0000deo",
            "https://media.example/space here",
            "https://localhost/video",
            "https://LOCALHOST./video",
            "https://api.localhost/video",
            "https://a.b.localhost/video",
            "https://127.0.0.1/video",
            "https://127.1/video",
            "https://127.0.0.254/video",
            "https://2130706433/video",
            "https://0x7f000001/video",
            "https://0177.0.0.1/video",
            "https://[::1]/video",
            "https://[0:0:0:0:0:0:0:1]/video",
            "https://[::]/video",
            "https://[::ffff:127.0.0.1]/video",
            "https://[::ffff:7f00:1]/video",
            "https://[::ffff:0:127.0.0.1]/video",
            "https://[::ffff:127.255.0.1]/video",
            "https://[::ffff:127.255.255.254]/video",
            "https://[::127.0.0.1]/video",
            "https://[::ffff:0.0.0.0]/video",
            "https://0.0.0.0/video",
            "https://0/video",
            "https://0x0/video",
            "https://0.0/video",
        )
        badUrls.forEachIndexed { index, bad ->
            try {
                assertRejected(sample.copy(links = listOf(link.copy(url = bad)) + sample.links.drop(1)))
            } catch (error: AssertionError) {
                throw AssertionError("badUrls index $index failed", error)
            }
        }

        // URL-shaped media/poster fields use the shared policy; header.url is metadata text.
        assertAccepted(sample.copy(header = sample.header.copy(url = "file:///etc/passwd")))
        assertAccepted(sample.copy(header = sample.header.copy(url = "https://user:pass@media.example/show")))
        assertRejected(sample.copy(header = sample.header.copy(poster = "https://127.0.0.1/poster.png")))
        assertRejected(sample.copy(episode = sample.episode.copy(poster = "https://localhost/poster.png")))
        assertRejected(
            sample.copy(
                links = listOf(
                    link.copy(audio = listOf(WireAudio("content://media/audio/1", emptyMap()))),
                ) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(subs = listOf(sample.subs[0].copy(url = "file:///tmp/sub.vtt"))),
        )
        assertRejected(
            sample.copy(header = sample.header.copy(poster = "https://user@media.example/poster.png")),
        )
        assertRejected(
            sample.copy(episode = sample.episode.copy(poster = "https://user@media.example/episode.png")),
        )
        assertRejected(
            sample.copy(
                links = listOf(
                    link.copy(audio = listOf(WireAudio("https://user:pass@media.example/audio", emptyMap()))),
                ) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(subs = listOf(sample.subs[0].copy(url = "https://user@media.example/sub.vtt"))),
        )

        // Referer is materialised as a header: ASCII http(s) URL only (same policy as every URL);
        // empty means absent. Invalid referer values are rejected; header values are bounded ASCII.
        val referers = listOf(
            "",
            "https://media.example/page",
            "https://media.example/path?email=user@media.example",
        )
        for (referer in referers) {
            val withReferer = sample.copy(
                links = listOf(link.copy(referer = referer)) + sample.links.drop(1),
            )
            val decoded = WireCodec.decode(
                WireCodec.encode(WireCodec.handoffEnvelope(withReferer, 4)),
            ) as WireMessage.Known
            assertEquals(referer, ((decoded.payload as Handoff).links[0]).referer)
        }
        for (badReferer in listOf(
            "android-app://com.example/page",
            "http://localhost/page",
            "file:///local/referer.html",
            "\u00A0https://user:pass@media.example/page",
            "\u202Fhttps://media.example/page",
            "https://media.example/page\r\nX-Injected: yes",
            "https://media.example/page\u0000tail",
            "https://media.example/page\u202Etail",
            "a".repeat(8_193),
            "https://user:pass@media.example/page",
            "https://user@media.example/page",
            "https://@media.example/page",
            "HTTPS://USER@media.example/page",
            "//user@media.example/page",
            "//@media.example/page",
        )) {
            assertRejected(
                sample.copy(
                    links = listOf(link.copy(referer = badReferer)) + sample.links.drop(1),
                ),
            )
        }

        // Decode validates too, before returning any known payload.
        val validEncoded = WireCodec.encode(WireCodec.handoffEnvelope(sample, 1))
        val root = json.parseToJsonElement(validEncoded) as JsonObject
        val body = root["body"] as JsonObject
        val header = body["header"] as JsonObject
        val badDecoded = JsonObject(
            root + ("body" to JsonObject(
                body + ("header" to JsonObject(header + ("url" to JsonPrimitive("header-secret\u0000")))),
            )),
        )
        val decodeError = assertThrowsWireFormat { WireCodec.decode(badDecoded.toString()) }
        assertNoValue(decodeError, "header-secret")

        // Credential headers (Cookie/Set-Cookie/Authorization/Proxy-Authorization) are allowed
        // over the paired encrypted session on links, subtitles and audio; values are preserved.
        val credentialNames = listOf(
            "Cookie", "cookie", "COOKIE",
            "Set-Cookie", "set-cookie", "SET-COOKIE",
            "Authorization", "authorization", "AUTHORIZATION",
            "Proxy-Authorization", "proxy-authorization", "PROXY-AUTHORIZATION",
        )
        for (name in credentialNames) {
            val secretValue = "secret-cookie-value"
            val accepted = sample.copy(
                links = listOf(
                    link.copy(
                        headers = mapOf(name to secretValue),
                        audio = listOf(WireAudio("https://media.example/audio/1", mapOf(name to secretValue))),
                    ),
                ) + sample.links.drop(1),
                subs = listOf(sample.subs[0].copy(headers = mapOf(name to secretValue))),
            )
            val decoded = WireCodec.decode(
                WireCodec.encode(WireCodec.handoffEnvelope(accepted, 58)),
            ) as WireMessage.Known
            val payload = decoded.payload as Handoff
            val decodedLink = payload.links[0] as WireLink.Direct
            assertEquals(mapOf(name to secretValue), decodedLink.headers)
            assertEquals(mapOf(name to secretValue), decodedLink.audio.single().headers)
            assertEquals(mapOf(name to secretValue), payload.subs[0].headers)
            assertFalse(decodedLink.toString().contains(secretValue))
            assertFalse(decodedLink.audio.single().toString().contains(secretValue))
            assertFalse(payload.subs[0].toString().contains(secretValue))
        }

        // Header values remain valid and unchanged across round-trip (including credentials).
        val keptHeaders = mapOf(
            "Referer" to "https://media.example/page",
            "User-Agent" to "TVLinkTest/1.0",
            "Cookie" to "session=placeholder-cookie-value",
            "Authorization" to "Bearer placeholder-auth-value",
            "X-Cookie" to "not-a-credential",
            "Cookie2" to "also-not-a-credential",
            "X-Authorization" to "still-not-a-credential",
        )
        val kept = sample.copy(
            links = listOf(link.copy(headers = keptHeaders)) + sample.links.drop(1),
        )
        val keptDecoded = WireCodec.decode(
            WireCodec.encode(WireCodec.handoffEnvelope(kept, 2)),
        ) as WireMessage.Known
        assertEquals(keptHeaders, ((keptDecoded.payload as Handoff).links[0]).headers)
        assertEquals("https://media.example/page", ((keptDecoded.payload as Handoff).links[0]).referer)

        // Valid public http(s) URLs, including TEST-NET and mapped public IPv6, stay accepted.
        val goodUrls = listOf(
            "http://media.example/video",
            "https://media.example:8443/video",
            "https://192.0.2.1/video",
            "https://[2001:db8::1]/video",
            "https://[::ffff:192.0.2.1]/video",
            "https://sub.localhost.example/video",
        )
        for (good in goodUrls) {
            val handoff = sample.copy(
                links = listOf(link.copy(url = good)) + sample.links.drop(1),
            )
            val decoded = WireCodec.decode(
                WireCodec.encode(WireCodec.handoffEnvelope(handoff, 3)),
            ) as WireMessage.Known
            assertEquals(good, ((decoded.payload as Handoff).links[0] as WireLink.Direct).url)
        }
    }

    @Test
    fun handoff_enforces_serialized_budget_within_noise_ceiling() {
        assertEquals(60_000, WireCodec.MAX_HANDOFF_BODY_UTF8_BYTES)
        assertEquals(65_519, WireCodec.MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES)
        assertEquals(65_535, WireCodec.MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES + 16)

        val sample = sampleHandoff()
        val validEncoded = WireCodec.encode(WireCodec.handoffEnvelope(sample, 1))
        val root = json.parseToJsonElement(validEncoded) as JsonObject
        val body = root["body"] as JsonObject

        fun bodyWithPad(pad: String): JsonObject = JsonObject(body + ("pad" to JsonPrimitive(pad)))
        fun bodyBytes(value: JsonObject): Int =
            json.encodeToString(JsonElement.serializer(), value).toByteArray(Charsets.UTF_8).size

        val baseBodyBytes = bodyBytes(bodyWithPad(""))
        val pad60000 = "x".repeat(60_000 - baseBodyBytes)
        val body60000 = bodyWithPad(pad60000)
        assertEquals(60_000, bodyBytes(body60000))
        val encodedBody60000 = json.encodeToString(
            JsonElement.serializer(),
            JsonObject(root + ("body" to body60000)),
        )
        assertTrue(encodedBody60000.toByteArray(Charsets.UTF_8).size <= 65_519)
        assertTrue(WireCodec.decode(encodedBody60000) is WireMessage.Known)
        assertTrue(WireCodec.encode(WireEnvelope(1, 1, t = "Handoff", body = body60000)).isNotEmpty())

        val body60001 = bodyWithPad(pad60000 + "x")
        assertEquals(60_001, bodyBytes(body60001))
        val decodeOverBody = assertThrowsWireFormat {
            WireCodec.decode(
                json.encodeToString(
                    JsonElement.serializer(),
                    JsonObject(root + ("body" to body60001)),
                ),
            )
        }
        assertTrue(decodeOverBody.message!!.contains("60000"))
        val encodeOverBody = assertThrowsWireFormat {
            WireCodec.encode(WireEnvelope(1, 1, t = "Handoff", body = body60001))
        }
        assertTrue(encodeOverBody.message!!.contains("60000"))

        // Multibyte UTF-8 is measured in bytes, not code units.
        val remaining = 60_000 - baseBodyBytes
        val multibytePad = (if (remaining % 2 == 1) "x" else "") + "é".repeat(remaining / 2)
        val multibyteBody60000 = bodyWithPad(multibytePad)
        assertEquals(60_000, bodyBytes(multibyteBody60000))
        val encodedMultibyte = json.encodeToString(
            JsonElement.serializer(),
            JsonObject(root + ("body" to multibyteBody60000)),
        )
        assertTrue(encodedMultibyte.toByteArray(Charsets.UTF_8).size <= 65_519)
        assertTrue(WireCodec.decode(encodedMultibyte) is WireMessage.Known)
        val multibyteBody60001 = bodyWithPad(multibytePad + "é")
        assertTrue(bodyBytes(multibyteBody60001) > 60_000)
        assertThrowsWireFormat {
            WireCodec.decode(
                json.encodeToString(
                    JsonElement.serializer(),
                    JsonObject(root + ("body" to multibyteBody60001)),
                ),
            )
        }

        // Any encoded envelope plaintext is capped at 65_519 UTF-8 bytes.
        val emptyPadEnvelope = WireEnvelope(
            v = 1,
            seq = 1,
            t = "FutureType",
            body = JsonObject(mapOf("pad" to JsonPrimitive(""))),
        )
        val baseEnvelopeBytes = WireCodec.encode(emptyPadEnvelope).toByteArray(Charsets.UTF_8).size
        val padNeeded = 65_519 - baseEnvelopeBytes
        val envelopeAtLimit = emptyPadEnvelope.copy(
            body = JsonObject(mapOf("pad" to JsonPrimitive("x".repeat(padNeeded)))),
        )
        val encodedAtLimit = WireCodec.encode(envelopeAtLimit)
        assertEquals(65_519, encodedAtLimit.toByteArray(Charsets.UTF_8).size)
        assertEquals(WireMessage.Ignore, WireCodec.decode(encodedAtLimit))

        val envelopeOver = envelopeAtLimit.copy(
            body = JsonObject(mapOf("pad" to JsonPrimitive("x".repeat(padNeeded + 1)))),
        )
        val encodeOverEnvelope = assertThrowsWireFormat { WireCodec.encode(envelopeOver) }
        assertTrue(encodeOverEnvelope.message!!.contains("65519"))
        val rawOverEnvelope = encodedAtLimit.replace("\"pad\":\"", "\"pad\":\"x")
        assertEquals(65_520, rawOverEnvelope.toByteArray(Charsets.UTF_8).size)
        val decodeOverEnvelope = assertThrowsWireFormat { WireCodec.decode(rawOverEnvelope) }
        assertTrue(decodeOverEnvelope.message!!.contains("65519"))
    }

    @Test
    fun handoff_enforces_size_and_count_limits() {
        val sample = sampleHandoff()
        val baseLink = sample.links[0] as WireLink.Direct
        val baseSub = sample.subs[0]
        fun linkAt(index: Int): WireLink.Direct = baseLink.copy(
            name = "Link $index",
            url = "https://media.example/video/$index",
        )
        fun assertAccepted(handoff: Handoff) {
            val decoded = WireCodec.decode(
                WireCodec.encode(WireCodec.handoffEnvelope(handoff, 50)),
            ) as WireMessage.Known
            assertEquals(handoff, decoded.payload)
        }

        // Count ceilings.
        assertAccepted(sample.copy(links = List(64) { linkAt(it) }, preferredLink = null))
        assertRejected(sample.copy(links = List(65) { linkAt(it) }, preferredLink = null))
        assertAccepted(sample.copy(subs = List(64) { baseSub.copy(url = "https://media.example/s/$it.vtt") }))
        assertRejected(sample.copy(subs = List(65) { baseSub.copy(url = "https://media.example/s/$it.vtt") }))
        val audioAtLimit = List(16) { WireAudio("https://media.example/a/$it", emptyMap()) }
        assertAccepted(sample.copy(links = listOf(baseLink.copy(audio = audioAtLimit)) + sample.links.drop(1)))
        assertRejected(
            sample.copy(
                links = listOf(
                    baseLink.copy(audio = audioAtLimit + WireAudio("https://media.example/a/16", emptyMap())),
                ) + sample.links.drop(1),
            ),
        )
        val headersAtLimit = (0 until 64).associate { "X-H-$it" to "v" }
        assertAccepted(
            sample.copy(
                links = listOf(baseLink.copy(headers = headersAtLimit)) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(
                links = listOf(
                    baseLink.copy(headers = headersAtLimit + ("X-Extra" to "v")),
                ) + sample.links.drop(1),
            ),
        )

        // Header name/value byte bounds.
        val name32 = "X-" + "a".repeat(30)
        val name33 = "X-" + "a".repeat(31)
        assertEquals(32, HandoffValidation.utf8Size(name32))
        assertAccepted(
            sample.copy(
                links = listOf(baseLink.copy(headers = mapOf(name32 to "v"))) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(
                links = listOf(baseLink.copy(headers = mapOf(name33 to "v"))) + sample.links.drop(1),
            ),
        )
        val value4096 = "a".repeat(4096)
        assertEquals(4096, HandoffValidation.utf8Size(value4096))
        // Header values must be ASCII even when within the byte bound.
        assertRejected(
            sample.copy(
                links = listOf(baseLink.copy(headers = mapOf("X-V" to "é".repeat(2048)))) + sample.links.drop(1),
            ),
        )
        assertAccepted(
            sample.copy(
                links = listOf(baseLink.copy(headers = mapOf("X-V" to value4096))) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(
                links = listOf(baseLink.copy(headers = mapOf("X-V" to value4096 + "a"))) + sample.links.drop(1),
            ),
        )

        // URL byte bound, including multibyte UTF-8.
        val urlPrefix = "https://media.example/"
        val prefixBytes = HandoffValidation.utf8Size(urlPrefix)
        val url8192 = urlPrefix + "a".repeat(8192 - prefixBytes)
        assertEquals(8192, HandoffValidation.utf8Size(url8192))
        assertAccepted(sample.copy(links = listOf(baseLink.copy(url = url8192)), preferredLink = 0, subs = emptyList()))
        assertRejected(sample.copy(links = listOf(baseLink.copy(url = url8192 + "a")), preferredLink = 0, subs = emptyList()))
        val remainingUrl = 8192 - prefixBytes
        val urlMultibyte = urlPrefix + (if (remainingUrl % 2 == 1) "a" else "") +
            "é".repeat(remainingUrl / 2)
        assertEquals(8192, HandoffValidation.utf8Size(urlMultibyte))
        assertAccepted(
            sample.copy(
                links = listOf(baseLink.copy(url = urlMultibyte)),
                preferredLink = 0,
                subs = emptyList(),
            ),
        )
        assertRejected(
            sample.copy(
                links = listOf(baseLink.copy(url = urlMultibyte + "a")),
                preferredLink = 0,
                subs = emptyList(),
            ),
        )

        // Human-readable names are capped at 256 UTF-8 bytes.
        val name256 = "é".repeat(128)
        assertEquals(256, HandoffValidation.utf8Size(name256))
        assertAccepted(sample.copy(header = sample.header.copy(name = name256)))
        assertRejected(sample.copy(header = sample.header.copy(name = name256 + "a")))
        assertRejected(
            sample.copy(
                links = listOf(baseLink.copy(name = name256 + "a")) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(subs = listOf(baseSub.copy(originalName = name256 + "a"))),
        )
        assertRejected(sample.copy(episode = sample.episode.copy(headerName = name256 + "a")))

        // reasonDetail is capped at 64 UTF-8 bytes.
        val detail64 = "é".repeat(32)
        assertEquals(64, HandoffValidation.utf8Size(detail64))
        val status64 = HandoffStatus(
            id = "status-1",
            state = HandoffState.REJECTED,
            reason = HandoffReason.profile_mismatch,
            reasonDetail = detail64,
        )
        assertEquals(
            status64,
            (WireCodec.decode(
                WireCodec.encode(WireCodec.handoffStatusEnvelope(status64, 51)),
            ) as WireMessage.Known).payload,
        )
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(status64.copy(reasonDetail = detail64 + "a"), 52)
        }

        // Opaque IDs are non-blank ASCII [A-Za-z0-9._-] and <= 128 bytes.
        val id128 = "a".repeat(128)
        assertAccepted(sample.copy(id = id128))
        assertRejected(sample.copy(id = id128 + "a"))
        for (badId in listOf("", " ", "id/token", "https://evil.example", "id with space", "é")) {
            assertRejected(sample.copy(id = badId))
            assertThrowsWireFormat {
                WireCodec.handoffStatusEnvelope(
                    HandoffStatus(id = badId, state = HandoffState.RECEIVED),
                    53,
                )
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingOfferEnvelope(
                    ProfileBindingOffer(badId, 0, "Phone Profile", "Pixel 9"),
                    54,
                )
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingQuoteEnvelope(
                    ProfileBindingQuote(badId, 0, "TV Profile", "Living Room TV", "Pixel 9", "0123456789abcdef0123456789abcdef"),
                    55,
                )
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingDecisionEnvelope(
                    ProfileBindingDecision(badId, approved = false),
                    56,
                )
            }
        }
        // Binding ids are exactly 32 lowercase hex chars; account indices non-negative.
        val validBindingId = "0123456789abcdef0123456789abcdef"
        assertAccepted(sample.copy(profile = sample.profile.copy(bindingId = validBindingId)))
        for (badBindingId in listOf(
            "",
            "0".repeat(31),
            "0".repeat(33),
            "A".repeat(32),
            "g".repeat(32),
            "0123456789abcdef0123456789abcdeF",
        )) {
            assertRejected(sample.copy(profile = sample.profile.copy(bindingId = badBindingId)))
        }
        assertRejected(sample.copy(profile = sample.profile.copy(phoneAccountKeyIndex = -1)))
        assertAccepted(sample.copy(profile = sample.profile.copy(phoneAccountKeyIndex = 0)))
        assertRejected(sample.copy(profile = sample.profile.copy(tvAccountKeyIndex = -1)))
        assertAccepted(sample.copy(profile = sample.profile.copy(tvAccountKeyIndex = 0)))

        // Episode numeric fields are non-negative; future siblings are bounded.
        assertRejected(sample.copy(episode = sample.episode.copy(episode = -1)))
        assertRejected(sample.copy(episode = sample.episode.copy(index = -1)))
        assertRejected(sample.copy(episode = sample.episode.copy(position = -1L)))
        assertRejected(sample.copy(episode = sample.episode.copy(duration = -1L)))
        assertAccepted(sample.copy(siblings = listOf(sample.episode)))
        assertRejected(sample.copy(siblings = List(65) { sample.episode }))

        val offer = ProfileBindingOffer("request-1", 0, "Phone Profile", "Pixel 9")
        val quote = ProfileBindingQuote("request-1", 0, "TV Profile", "Living Room TV", "Pixel 9", validBindingId)
        assertTrue(WireCodec.profileBindingOfferEnvelope(offer, 57).t == "ProfileBindingOffer")
        assertThrowsWireFormat {
            WireCodec.profileBindingOfferEnvelope(offer.copy(phoneAccountKeyIndex = -1), 58)
        }
        assertTrue(WireCodec.profileBindingQuoteEnvelope(quote, 59).t == "ProfileBindingQuote")
        assertThrowsWireFormat {
            WireCodec.profileBindingQuoteEnvelope(quote.copy(tvAccountKeyIndex = -1), 60)
        }
        for (badBindingId in listOf("", "0".repeat(31), "A".repeat(32), "g".repeat(32))) {
            assertThrowsWireFormat {
                WireCodec.profileBindingQuoteEnvelope(quote.copy(bindingId = badBindingId), 61)
            }
        }
        assertThrowsWireFormat {
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision("request-1", approved = true, bindingId = "not-32-hex"),
                62,
            )
        }
        assertThrowsWireFormat {
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision("request-1", approved = true, bindingId = null),
                63,
            )
        }
        assertThrowsWireFormat {
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision("request-1", approved = false, bindingId = validBindingId),
                64,
            )
        }
        assertTrue(
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision("request-1", approved = true, bindingId = validBindingId),
                65,
            ).t == "ProfileBindingDecision",
        )
        assertTrue(
            WireCodec.profileBindingDecisionEnvelope(
                ProfileBindingDecision("request-1", approved = false),
                66,
            ).t == "ProfileBindingDecision",
        )
    }

    @Test
    fun header_policy_is_case_insensitive() {
        val sample = sampleHandoff()
        val link = sample.links[0] as WireLink.Direct
        val credentialNames = listOf(
            "Cookie", "cookie", "COOKIE", "cOoKiE",
            "Set-Cookie", "set-cookie", "SET-COOKIE",
            "Authorization", "authorization", "AUTHORIZATION",
            "Proxy-Authorization", "proxy-authorization", "PROXY-AUTHORIZATION",
        )
        for (name in credentialNames) {
            val value = "secret-header-value"
            val accepted = sample.copy(
                links = listOf(
                    link.copy(
                        headers = mapOf(name to value),
                        audio = listOf(WireAudio("https://media.example/audio/1", mapOf(name to value))),
                    ),
                ) + sample.links.drop(1),
                subs = listOf(sample.subs[0].copy(headers = mapOf(name to value))),
            )
            val decoded = WireCodec.decode(
                WireCodec.encode(WireCodec.handoffEnvelope(accepted, 70)),
            ) as WireMessage.Known
            val payload = decoded.payload as Handoff
            assertEquals(mapOf(name to value), (payload.links[0] as WireLink.Direct).headers)
            assertEquals(mapOf(name to value), (payload.links[0] as WireLink.Direct).audio.single().headers)
            assertEquals(mapOf(name to value), payload.subs[0].headers)
            assertFalse(payload.toString().contains(value))
        }

        // Whitespace tricks are invalid header names, not credential bypasses; they fail closed.
        for (name in listOf(" Cookie", "Cookie ", "\tCookie", "Set-Cookie\t")) {
            assertRejected(
                sample.copy(
                    links = listOf(link.copy(headers = mapOf(name to "value"))) + sample.links.drop(1),
                ),
            )
        }

        // Case-variant duplicates fail closed at TV validation; sender sanitizes to one winner.
        assertRejected(
            sample.copy(
                links = listOf(
                    link.copy(headers = mapOf("X-Metadata" to "one", "x-metadata" to "two")),
                ) + sample.links.drop(1),
            ),
        )
        assertRejected(
            sample.copy(
                subs = listOf(
                    sample.subs[0].copy(
                        headers = mapOf("X-Sub" to "one", "x-sub" to "two"),
                    ),
                ),
            ),
        )
        assertRejected(
            sample.copy(
                links = listOf(
                    link.copy(
                        audio = listOf(
                            WireAudio(
                                "https://media.example/audio/1",
                                mapOf("X-Audio" to "one", "x-audio" to "two"),
                            ),
                        ),
                    ),
                ) + sample.links.drop(1),
            ),
        )

        // All valid header names/values preserve original casing/value (credentials included).
        val allowed = mapOf(
            "Referer" to "https://media.example/page",
            "Referer-Info" to "https://media.example/other",
            "User-Agent" to "TVLinkTest/1.0",
            "Cookie" to "session=placeholder-cookie-value",
            "Set-Cookie" to "placeholder-set-cookie-value",
            "Authorization" to "Bearer placeholder-auth-value",
            "Proxy-Authorization" to "Basic placeholder-proxy-value",
            "X-Cookie" to "value-1",
            "X-Authorization" to "value-2",
            "Cookie2" to "value-3",
            "Set-Cookie2" to "value-4",
            "X-Metadata" to "value-5",
        )
        val accepted = sample.copy(
            links = listOf(
                link.copy(
                    headers = allowed,
                    audio = listOf(WireAudio("https://media.example/audio/1", allowed)),
                ),
            ) + sample.links.drop(1),
            subs = listOf(sample.subs[0].copy(headers = allowed)),
        )
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.handoffEnvelope(accepted, 71)),
        ) as WireMessage.Known
        val payload = decoded.payload as Handoff
        assertEquals(allowed, (payload.links[0] as WireLink.Direct).headers)
        assertEquals(allowed, (payload.links[0] as WireLink.Direct).audio.single().headers)
        assertEquals(allowed, payload.subs[0].headers)
    }

    @Test
    fun consent_text_and_reason_detail_policies() {
        val invalidTexts = listOf(
            "", "   ", "a\u0000b", "a\nb", "a\rb", "a\tb",
            "a\u202Ab", "a\u2066b", "a\u200Eb",
            "a\u2028b", "a\u2029b",
        )
        val offer = ProfileBindingOffer("request-1", 0, "Phone Profile", "Pixel 9")
        val quote = ProfileBindingQuote("request-1", 0, "TV Profile", "Living Room TV", "Pixel 9", "0123456789abcdef0123456789abcdef")
        for (bad in invalidTexts) {
            assertThrowsWireFormat {
                WireCodec.profileBindingOfferEnvelope(offer.copy(phoneProfileName = bad), 80)
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingOfferEnvelope(offer.copy(phoneName = bad), 81)
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingQuoteEnvelope(quote.copy(tvProfileName = bad), 82)
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingQuoteEnvelope(quote.copy(tvName = bad), 83)
            }
            assertThrowsWireFormat {
                WireCodec.profileBindingQuoteEnvelope(quote.copy(phoneName = bad), 84)
            }
        }
        val name256 = "é".repeat(128)
        val name258 = "é".repeat(129)
        val nameAtLimit = WireCodec.decode(
            WireCodec.encode(
                WireCodec.profileBindingOfferEnvelope(offer.copy(phoneProfileName = name256), 85),
            ),
        ) as WireMessage.Known
        assertEquals(name256, (nameAtLimit.payload as ProfileBindingOffer).phoneProfileName)
        assertThrowsWireFormat {
            WireCodec.profileBindingOfferEnvelope(offer.copy(phoneProfileName = name258), 86)
        }
        val unicodeName = "客厅电视"
        val quoteDecoded = WireCodec.decode(
            WireCodec.encode(
                WireCodec.profileBindingQuoteEnvelope(
                    quote.copy(tvProfileName = "Living Room", tvName = unicodeName),
                    87,
                ),
            ),
        ) as WireMessage.Known
        assertEquals("Living Room", (quoteDecoded.payload as ProfileBindingQuote).tvProfileName)
        assertEquals(unicodeName, (quoteDecoded.payload as ProfileBindingQuote).tvName)

        // reasonDetail only for REJECTED + profile_mismatch, no URL/control/format.
        val rejected = HandoffStatus(
            id = "status-1",
            state = HandoffState.REJECTED,
            reason = HandoffReason.profile_mismatch,
            reasonDetail = "Living Room",
        )
        assertTrue(
            WireCodec.handoffStatusEnvelope(rejected, 88).t == "HandoffStatus",
        )
        assertTrue(
            WireCodec.handoffStatusEnvelope(rejected.copy(reasonDetail = null), 89).t == "HandoffStatus",
        )
        for ((index, name) in listOf(
            "Kids: A",
            "Tel: A",
            "File: A",
            "The www Show",
        ).withIndex()) {
            val colonName = WireCodec.decode(
                WireCodec.encode(
                    WireCodec.handoffStatusEnvelope(
                        rejected.copy(reasonDetail = name),
                        93L + index,
                    ),
                ),
            ) as WireMessage.Known
            assertEquals(name, (colonName.payload as HandoffStatus).reasonDetail)
        }
        val badDetails = listOf(
            "a\u0000b", "a\nb", "a\rb", "a\u202Eb", "a\u2028b", "a\u2029b",
            "https://evil.example/profile", "https://user@evil.example/profile",
            "//evil.example/profile", "  //evil.example/profile",
            "é".repeat(33),
        )
        for (bad in badDetails) {
            assertThrowsWireFormat {
                WireCodec.handoffStatusEnvelope(rejected.copy(reasonDetail = bad), 90)
            }
        }
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(
                rejected.copy(reason = HandoffReason.not_ready, reasonDetail = "Living Room"),
                91,
            )
        }
        assertThrowsWireFormat {
            WireCodec.handoffStatusEnvelope(
                HandoffStatus(
                    id = "status-1",
                    state = HandoffState.STARTED,
                    reasonDetail = "Living Room",
                ),
                92,
            )
        }
    }

    @Test
    fun unknown_enums_statuses_and_errors_are_sanitized() {
        val sample = sampleHandoff()
        val encoded = WireCodec.encode(WireCodec.handoffEnvelope(sample, 1))
        val root = json.parseToJsonElement(encoded) as JsonObject
        val body = root["body"] as JsonObject
        val links = body["links"] as JsonArray
        val firstLink = links[0] as JsonObject
        for (kind in listOf("Drm", "Playlist", "UnknownKind")) {
            val badLink = JsonObject(firstLink + ("kind" to JsonPrimitive(kind)))
            val badBody = JsonObject(
                body + ("links" to JsonArray(listOf<JsonElement>(badLink) + links.drop(1))),
            )
            val badEnvelope = JsonObject(root + ("body" to badBody))
            val error = assertThrowsWireFormat { WireCodec.decode(badEnvelope.toString()) }
            assertNoValue(error, kind)
        }

        val status = HandoffStatus(
            id = "status-1",
            state = HandoffState.REJECTED,
            reason = HandoffReason.unsupported,
        )
        val statusEncoded = WireCodec.encode(WireCodec.handoffStatusEnvelope(status, 2))
        val statusRoot = json.parseToJsonElement(statusEncoded) as JsonObject
        val statusBody = statusRoot["body"] as JsonObject
        for ((field, value) in listOf("state" to "BOGUS_STATE", "reason" to "BOGUS_REASON")) {
            val badStatusBody = JsonObject(statusBody + (field to JsonPrimitive(value)))
            val badStatus = JsonObject(statusRoot + ("body" to badStatusBody))
            val error = assertThrowsWireFormat { WireCodec.decode(badStatus.toString()) }
            assertNoValue(error, value)
        }

        // Unknown envelope type remains Ignore even with an otherwise invalid re;
        // unknown JSON keys are ignored.
        val unknownEnvelope = WireCodec.encode(
            WireEnvelope(
                1,
                1,
                re = "not an opaque/id",
                t = "FutureType",
                body = JsonObject(mapOf("future" to JsonPrimitive("x"))),
            ),
        )
        assertEquals(WireMessage.Ignore, WireCodec.decode(unknownEnvelope))
        assertThrowsWireFormat {
            WireCodec.encode(
                WireEnvelope(
                    1,
                    1,
                    re = "not an opaque/id",
                    t = "HandoffStatus",
                    body = JsonObject(
                        mapOf(
                            "id" to JsonPrimitive("status-1"),
                            "state" to JsonPrimitive("RECEIVED"),
                        ),
                    ),
                ),
            )
        }

        // Error messages and toString never echo untrusted values.
        val secretUrl = "https://127.0.0.1/secret-path?token=secret-token-value"
        val secretHeaderValue = "secret-header-value"
        val bad = sample.copy(
            links = listOf((sample.links[0] as WireLink.Direct).copy(url = secretUrl)) +
                sample.links.drop(1),
        )
        val urlError = assertRejected(bad)
        assertNoValue(urlError, secretUrl)
        assertNoValue(urlError, "secret-token-value")
        val headerError = assertRejected(
            sample.copy(
                links = listOf(
                    (sample.links[0] as WireLink.Direct).copy(
                        headers = mapOf("Cookie" to secretHeaderValue + "\r\nInjected: yes"),
                    ),
                ) + sample.links.drop(1),
            ),
        )
        assertNoValue(headerError, secretHeaderValue)
        assertNoValue(headerError, "Injected")
        val envelope = WireEnvelope(
            v = 1,
            seq = 1,
            re = "peer-opaque",
            t = "https://127.0.0.1/secret-path?token=secret-token-value",
            body = JsonObject(mapOf("secret" to JsonPrimitive(secretUrl))),
        )
        assertNoTextSecret(envelope.toString(), secretUrl)
        assertNoTextSecret(envelope.toString(), "secret-token-value")
    }

    private val goodUrlVectors = listOf(
        "https://media.example",
        "https://media.example/",
        "http://a-b.example:8080/x?y=1|2&z={a}@b",
        "https://cdn_1.example/p/\u00e9.m3u8",
        "https://192.0.2.4:443/a",
        "https://[2001:db8::1]:8443/x",
        "HTTPS://X.example?q=a:b@c",
        "https://m.example./x",
    )
    private val badUrlVectors = listOf(
        "https://u:p@m.example/",
        "https://u@m.example",
        "\u00a0https://u:p@m.example/",
        "\u202fhttps://m.example/",
        " https://m.example",
        "https://m.example\\@x.example/",
        "https:\\\\m.example",
        "https://m.example/a\\b",
        "https://m.example:99999/",
        "https://m.example:0/",
        "https://m.example:/",
        "https://m.example:8a/",
        "https://[::1",
        "https://::1]/",
        "https://[::1::2]/",
        "https://[::gggg]/",
        "https:///x",
        "//m.example/",
        "m.example",
        "https://m.exa mple/",
        "https://m.example/\r\nX: y",
        "https://m.example/a\n",
        "https://m.example/\u00a0x",
        "https://m.example/\u202fx",
        "https://2130706433/",
        "https://0x7f.1/",
        "https://127.1/",
        "https://0177.0.0.1/",
        "ftp://m.example/",
        "https://m%40x.example/",
        "https://\uff4d.example/",
        "http://localhost/v",
        "http://sub.localhost/v",
        "http://127.0.0.1/v",
        "http://[::1]/v",
        "http://[::]/v",
        "http://[::ffff:127.0.0.1]/v",
        "http://[::ffff:7f00:1]/v",
        "http://[::127.0.0.1]/v",
        "",
    )

    private enum class Kind { URL, REFERER_FIELD, HEADER_REFERER, HEADER_ORIGIN }

    @Test
    fun header_url_accepts_opaque_metadata_and_rejects_blank_oversize_or_forbidden_text() {
        val sample = sampleHandoff()
        val accepted = listOf(
            """{"source":"fixture","episode":2001,"note":"opaque metadata"}""",
            "file:///etc/passwd",
            "https://user:pass@media.example/show",
            "https://127.0.0.1/secret",
            "fixture:episode/2001",
            "x".repeat(HandoffLimits.MAX_URL_UTF8_BYTES),
        )
        for (value in accepted) {
            assertAccepted(sample.copy(header = sample.header.copy(url = value)))
        }
        val rejected = listOf(
            "",
            "   ",
            "x".repeat(HandoffLimits.MAX_URL_UTF8_BYTES + 1),
            "\u00e9".repeat(HandoffLimits.MAX_URL_UTF8_BYTES / 2 + 1),
            "opaque\u0000metadata",
            "opaque\nmetadata",
            "opaque\u202Emetadata",
            "opaque\ud800metadata",
        )
        for (value in rejected) {
            val error = assertRejected(sample.copy(header = sample.header.copy(url = value)))
            if (value.startsWith("opaque")) {
                assertNoValue(error, "opaque")
            }
        }
    }

    @Test
    fun url_policy_reference_vectors_apply_to_every_location() {
        val sample = sampleHandoff()
        val link = sample.links[0] as WireLink.Direct
        val sub = sample.subs[0]
        val audio = link.audio[0]
        val locations = ArrayList<Triple<Kind, String, (String) -> Handoff>>()
        locations += Triple(Kind.URL, "link.url") { v -> sample.withLink(link.copy(url = v)) }
        locations += Triple(Kind.URL, "audio.url") { v ->
            sample.withLink(link.copy(audio = listOf(audio.copy(url = v))))
        }
        locations += Triple(Kind.URL, "sub.url") { v -> sample.copy(subs = listOf(sub.copy(url = v))) }
        locations += Triple(Kind.URL, "header.poster") { v ->
            sample.copy(header = sample.header.copy(poster = v))
        }
        locations += Triple(Kind.REFERER_FIELD, "link.referer") { v -> sample.withLink(link.copy(referer = v)) }
        for (name in listOf("Referer", "referer", "REFERER", "Origin", "origin", "ORIGIN")) {
            val kind = if (name.lowercase() == "referer") Kind.HEADER_REFERER else Kind.HEADER_ORIGIN
            locations += Triple(kind, "link.headers[$name]") { v ->
                sample.withLink(link.copy(headers = link.headers + (name to v)))
            }
            locations += Triple(kind, "audio.headers[$name]") { v ->
                sample.withLink(link.copy(audio = listOf(audio.copy(headers = audio.headers + (name to v)))))
            }
            locations += Triple(kind, "sub.headers[$name]") { v ->
                sample.copy(subs = listOf(sub.copy(headers = sub.headers + (name to v))))
            }
        }
        for ((kind, where, build) in locations) {
            for (good in goodUrlVectors) {
                // Non-ASCII is fine in URL fields but never in anything materialised as a header.
                val expectAccept = kind == Kind.URL || good.all { it.code < 0x80 }
                if (expectAccept) {
                    try {
                        assertAccepted(build(good))
                    } catch (e: AssertionError) {
                        throw AssertionError("expected accept at $where", e)
                    }
                } else {
                    val error = assertThrowsWireFormat { WireCodec.handoffEnvelope(build(good), 7) }
                    assertNoValue(error, "cdn_1")
                }
            }
            for (bad in badUrlVectors) {
                if (bad.isEmpty() && kind == Kind.REFERER_FIELD) continue // empty referer = absent
                val error = assertThrowsWireFormat { WireCodec.handoffEnvelope(build(bad), 7) }
                assertNoValue(error, "pass")
                if (bad.length > 8) assertNoValue(error, bad)
            }
            // Literal Origin "null" is the only non-URL value, and only for Origin headers.
            val nullHandoff = build("null")
            if (kind == Kind.HEADER_ORIGIN) {
                assertAccepted(nullHandoff)
            } else {
                assertThrowsWireFormat { WireCodec.handoffEnvelope(nullHandoff, 7) }
            }
            if (kind == Kind.REFERER_FIELD) assertAccepted(build(""))
            if (kind == Kind.HEADER_REFERER || kind == Kind.HEADER_ORIGIN) {
                assertThrowsWireFormat { WireCodec.handoffEnvelope(build(""), 7) }
            }
        }
        // Non-Referer/Origin headers: ASCII only, otherwise untouched values.
        assertRejected(sample.withLink(link.copy(headers = mapOf("X-Meta" to "caf\u00e9"))))
        assertRejected(sample.copy(subs = listOf(sub.copy(headers = mapOf("X-Meta" to "a\u00a0b")))))
        // Normal Referer/Origin/User-Agent unchanged across the round trip.
        val normal = mapOf(
            "Referer" to "https://media.example/page",
            "Origin" to "https://media.example",
            "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) TVLinkTest/1.0",
        )
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.handoffEnvelope(sample.withLink(link.copy(headers = normal)), 8)),
        ) as WireMessage.Known
        assertEquals(normal, ((decoded.payload as Handoff).links[0] as WireLink.Direct).headers)
    }

    private fun Handoff.withLink(link: WireLink): Handoff = copy(links = listOf(link) + links.drop(1))

    private fun assertAccepted(handoff: Handoff) {
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.handoffEnvelope(handoff, 100)),
        ) as WireMessage.Known
        assertEquals(handoff, decoded.payload)
    }

    private fun assertRejected(handoff: Handoff): WireFormatException = assertThrowsWireFormat {
        WireCodec.handoffEnvelope(handoff, 101)
    }

    private fun assertNoValue(error: WireFormatException, value: String) {
        assertFalse(error.message.orEmpty().contains(value))
        assertFalse(error.toString().contains(value))
    }

    private fun assertNoTextSecret(text: String, secret: String) {
        assertFalse(text.contains(secret))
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
            phoneAccountKeyIndex = 1,
            tvAccountKeyIndex = 2,
            bindingId = "0123456789abcdef0123456789abcdef",
        ),
        header = WireHeader(
            apiName = "TestApi",
            url = "https://media.example/show",
            type = WireMediaType.TvSeries,
            name = "Example Show",
            poster = "https://media.example/poster/show.png",
            id = 77,
        ),
        episode = WireEpisode(
            headerName = "Pilot",
            name = "Episode 1",
            poster = "https://media.example/poster/ep1.png",
            episode = 1,
            seasonIndex = 0,
            season = 1,
            data = "https://media.example/episode/data",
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
