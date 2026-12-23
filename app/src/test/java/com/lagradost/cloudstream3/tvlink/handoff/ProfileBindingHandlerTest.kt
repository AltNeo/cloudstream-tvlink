package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBindingHandlerTest {
    private val id1 = "0123456789abcdef0123456789abcdef"
    private val id2 = "fedcba9876543210fedcba9876543210"

    private class Fixture {
        val dir: File = File(Files.createTempDirectory("tvlink-handler-test").toFile(), "tvlink")
        val store = ProfileBindingStore(dir)
        val transport = RecordingTransport()
        val prompts = ArrayList<ProfileBindingPromptData?>()
        val results = ArrayList<ProfileBindingResult>()
        lateinit var handler: ProfileBindingHandler
    }

    private class RecordingTransport : ProfileBindingTransport {
        val quotes = ArrayList<ProfileBindingQuote>()
        val decisions = ArrayList<ProfileBindingDecision>()
        val statuses = ArrayList<com.lagradost.cloudstream3.lanlink.wire.HandoffStatus>()

        override fun sendOffer(offer: ProfileBindingOffer): Boolean = true
        override fun sendQuote(quote: ProfileBindingQuote): Boolean {
            quotes += quote
            return true
        }
        override fun sendDecision(decision: ProfileBindingDecision): Boolean {
            decisions += decision
            return true
        }
        override fun sendStatus(status: com.lagradost.cloudstream3.lanlink.wire.HandoffStatus): Boolean {
            statuses += status
            return true
        }
    }

    private fun fixture(ids: List<String> = listOf(id1, id2)): Fixture {
        val fx = Fixture()
        var index = 0
        val handler = ProfileBindingHandler(
            store = fx.store,
            transport = fx.transport,
            newBindingId = { ids[index++ % ids.size] },
            clockMillis = { 1_000L },
        )
        fx.handler = handler
        handler.onPromptChanged = { fx.prompts += it }
        handler.onResult = { fx.results += it }
        return fx
    }

    private fun session(
        peer: String = "phone-1",
        localDeviceId: String = "tv-1",
        token: String = "session-token-1",
        generation: Long = 1L,
        pinned: Boolean = true,
        authenticated: Boolean = true,
        playGranted: Boolean = true,
        eligible: Boolean = true,
        authorized: Boolean = true,
        profile: ProfileSnapshot = ProfileSnapshot(4, "Living Room Profile"),
        name: String = "Living Room TV",
    ) = ProfileBindingSessionContext(
        authenticatedPeerId = peer,
        localDeviceId = localDeviceId,
        sessionToken = token,
        sessionGeneration = generation,
        pinned = pinned,
        authenticated = authenticated,
        playGranted = playGranted,
        eligibleLocalHost = eligible,
        localAuthorized = authorized,
        localProfile = profile,
        localDeviceName = name,
    )

    private fun offer(requestId: String = "request-1") = ProfileBindingOffer(
        requestId = requestId,
        phoneAccountKeyIndex = 2,
        phoneProfileName = "Phone Profile",
        phoneName = "Pixel 9",
    )

    @Test
    fun tv_handler_rejects_offer_without_pinned_authenticated_eligible_host() {
        val invalid = listOf(
            session(pinned = false),
            session(authenticated = false),
            session(playGranted = false),
            session(eligible = false),
            session(authorized = false),
            session(profile = ProfileSnapshot(4, "Living Room Profile", locked = true)),
        )
        invalid.forEachIndexed { index, context ->
            val fx = fixture()
            assertFalse(fx.handler.onOffer(offer("request-$index"), context))
            assertTrue(fx.transport.quotes.isEmpty())
            assertTrue(fx.prompts.isEmpty())
            assertNull(fx.store.bindingFor("phone-1"))
        }
    }

    @Test
    fun tv_handler_requires_visible_prompt_explicit_tv_ok_and_phone_decision() {
        val fx = fixture()
        val context = session()
        val phoneDecision = ProfileBindingDecision("request-1", approved = true, bindingId = id1)

        assertTrue(fx.handler.onOffer(offer(), context))
        assertEquals(id1, fx.transport.quotes.single().bindingId)
        assertEquals(
            ProfileBindingPromptData("request-1", "Phone Profile", "Living Room TV", "Living Room Profile"),
            fx.prompts.last(),
        )
        assertFalse(fx.handler.hasVisiblePrompt)

        // Local TV OK before actual prompt visibility or before phone approval stores nothing.
        assertFalse(fx.handler.onTvOk("request-1", context))
        assertTrue(fx.handler.onTvPromptVisible("request-1"))
        assertTrue(fx.handler.hasVisiblePrompt)
        assertTrue(fx.handler.onTvOk("request-1", context))
        assertNull(fx.store.bindingFor("phone-1"))
        assertTrue(fx.transport.decisions.none { it.approved })

        // Phone approval is a separate independently sourced wire decision.
        assertTrue(fx.handler.onPhoneDecision(phoneDecision, context))
        val saved = fx.store.bindingFor("phone-1")
        assertNotNull(saved)
        assertEquals(id1, saved!!.bindingId)
        assertEquals(1, fx.transport.decisions.count { it.approved && it.bindingId == id1 })
        val result = fx.results.last()
        assertEquals(ProfileBindingOutcome.APPROVED, result.outcome)
        assertNull(fx.handler.activeRequestId)
        assertNull(fx.prompts.last())
    }

    @Test
    fun tv_handler_issues_fresh_random_id_each_quote_and_rejects_unquoted_or_replayed_decision() {
        val fx = fixture()
        val context = session()
        assertTrue(fx.handler.onOffer(offer("request-1"), context))
        assertEquals(id1, fx.transport.quotes.last().bindingId)
        assertTrue(fx.handler.onTvPromptVisible("request-1"))

        // Arbitrary/unquoted wire binding id cannot approve.
        assertFalse(fx.handler.onPhoneDecision(
            ProfileBindingDecision("request-1", approved = true, bindingId = id2),
            context,
        ))
        assertNull(fx.store.bindingFor("phone-1"))
        assertTrue(fx.handler.onTvOk("request-1", context))
        assertNull(fx.store.bindingFor("phone-1"))

        // A second Offer while request-1 is still active is rejected explicitly for its own id
        // and never replaces the active request/prompt or consumes a fresh binding id.
        assertFalse(fx.handler.onOffer(offer("request-2"), context))
        assertEquals(listOf(id1), fx.transport.quotes.map { it.bindingId })
        assertEquals(listOf(ProfileBindingDecision("request-2", approved = false)), fx.transport.decisions)
        assertEquals("request-1", fx.handler.activeRequestId)
        assertTrue(fx.handler.hasVisiblePrompt)
        assertEquals("request-1", fx.prompts.last()?.requestId)

        // Ending the first op locally lets a later send get the next fresh random id.
        assertTrue(fx.handler.checkTimeout(61_000L))
        assertNull(fx.handler.activeRequestId)
        assertNull(fx.store.bindingFor("phone-1"))
        assertFalse(fx.handler.onPhoneDecision(
            ProfileBindingDecision("request-1", approved = true, bindingId = id1),
            context,
        ))
        assertTrue(fx.handler.onOffer(offer("request-2"), context))
        assertEquals(id2, fx.transport.quotes.last().bindingId)
        assertTrue(fx.prompts.last()!!.requestId == "request-2")
        assertFalse(fx.handler.onPhoneDecision(
            ProfileBindingDecision("request-1", approved = true, bindingId = id1),
            context,
        ))
        assertNull(fx.store.bindingFor("phone-1"))
    }

    @Test
    fun tv_handler_two_peers_with_colliding_ids_stay_fenced_and_distinct() {
        // Same requestId + same bindingId on two authenticated peer sessions never cross-control.
        val fx = fixture(ids = listOf(id1))
        val contextA = session(peer = "phone-a")
        val contextB = session(peer = "phone-b")
        assertTrue(fx.handler.onOffer(offer("collide"), contextA))
        assertTrue(fx.handler.onTvPromptVisible("collide"))
        assertEquals(id1, fx.transport.quotes.single().bindingId)

        // Second Offer with colliding id from another peer is rejected without replacing peer A.
        assertFalse(fx.handler.onOffer(offer("collide-b"), contextB))
        assertEquals(listOf(ProfileBindingDecision("collide-b", approved = false)), fx.transport.decisions)
        assertEquals("collide", fx.handler.activeRequestId)

        // A cross-peer decision/ok cannot approve the active peer-A prompt or store peer-B.
        assertFalse(fx.handler.onPhoneDecision(
            ProfileBindingDecision("collide", approved = true, bindingId = id1),
            contextB,
        ))
        assertNull(fx.store.bindingFor("phone-a"))
        assertNull(fx.store.bindingFor("phone-b"))
        assertNull(fx.handler.activeRequestId)

        // Peer A completes independently; peer B's same id cannot reuse peer A's durable binding.
        assertTrue(fx.handler.onOffer(offer("collide"), contextA))
        assertEquals(id1, fx.transport.quotes.last().bindingId)
        assertTrue(fx.handler.onTvPromptVisible("collide"))
        assertTrue(fx.handler.onTvOk("collide", contextA))
        assertTrue(fx.handler.onPhoneDecision(
            ProfileBindingDecision("collide", approved = true, bindingId = id1),
            contextA,
        ))
        assertEquals(id1, fx.store.bindingFor("phone-a")?.bindingId)
        assertNull(fx.store.bindingFor("phone-b"))
        assertTrue(fx.handler.onOffer(offer("collide"), contextB))
        assertNull(fx.store.bindingFor("phone-b"))
        assertTrue(fx.handler.onTvPromptVisible("collide"))
        assertEquals("collide", fx.handler.activeRequestId)
        assertNull(fx.store.bindingFor("phone-b"))
    }

    @Test
    fun tv_handler_replay_crosspeer_fence_and_consent_timeout_fail_closed() {
        var now = 5_000L
        val fx = Fixture()
        var index = 0
        val handler = ProfileBindingHandler(
            store = fx.store,
            transport = fx.transport,
            newBindingId = { listOf(id1, id2)[index++ % 2] },
            clockMillis = { now },
        )
        handler.onPromptChanged = { fx.prompts += it }
        handler.onResult = { fx.results += it }
        val context = session()

        // Cross-peer decision clears pending prompt with no store.
        assertTrue(handler.onOffer(offer("request-1"), context))
        assertTrue(handler.onTvPromptVisible("request-1"))
        assertFalse(handler.onPhoneDecision(
            ProfileBindingDecision("request-1", approved = true, bindingId = id1),
            session(peer = "peer-b"),
        ))
        assertNull(fx.store.bindingFor("phone-1"))
        assertNull(fx.prompts.last())
        assertNull(handler.activeRequestId)

        // Background/account-selector fence cancels UI and pending with no effects.
        assertTrue(handler.onOffer(offer("request-2"), context))
        assertTrue(handler.onTvPromptVisible("request-2"))
        // Ineligible/background offer clears the existing pending prompt with no effects.
        assertFalse(handler.onOffer(offer("ignore"), session(eligible = false)))
        assertNull(handler.activeRequestId)
        assertFalse(handler.onLocalStateChanged(session(eligible = false)))
        assertNull(fx.prompts.last())
        assertNull(fx.store.bindingFor("phone-1"))

        // Consent timeout: 10 s play timeout does not fire; 60 s consent timeout does.
        assertTrue(handler.onOffer(offer("request-3"), context))
        assertFalse(handler.checkTimeout(now + PROFILE_PLAY_START_TIMEOUT_MS))
        assertTrue(handler.checkTimeout(now + PROFILE_CONSENT_TIMEOUT_MS))
        assertNull(handler.activeRequestId)
        assertNull(fx.prompts.last())
        assertEquals(ProfileBindingOutcome.TIMED_OUT, fx.results.last().outcome)
        assertNull(fx.store.bindingFor("phone-1"))
    }
}
