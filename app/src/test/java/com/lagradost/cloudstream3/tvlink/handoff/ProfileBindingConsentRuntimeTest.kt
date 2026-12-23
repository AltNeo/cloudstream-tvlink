package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.ProfileConsentRole
import com.lagradost.cloudstream3.tvlink.TvLinkProfileConsent
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBindingConsentRuntimeTest {
    private val id1 = "0123456789abcdef0123456789abcdef"
    private val id2 = "fedcba9876543210fedcba9876543210"
    private val PHONE_ID = "phone-1"
    private val TV_ID = "tv-1"

    private class Fixture {
        val root: File = Files.createTempDirectory("tvlink-consent-test").toFile()
        val dir: File = File(root, "tvlink")
        val store = ProfileBindingStore(dir)
        val transport = RecordingTransport()
    }

    private class RecordingTransport : ProfileBindingTransport {
        val offers = ArrayList<ProfileBindingOffer>()
        val quotes = ArrayList<ProfileBindingQuote>()
        val decisions = ArrayList<ProfileBindingDecision>()
        val statuses = ArrayList<com.lagradost.cloudstream3.lanlink.wire.HandoffStatus>()
        var onDecision: ((ProfileBindingDecision) -> Unit)? = null

        override fun sendOffer(offer: ProfileBindingOffer): Boolean {
            offers += offer
            return true
        }

        override fun sendQuote(quote: ProfileBindingQuote): Boolean {
            quotes += quote
            return true
        }

        override fun sendDecision(decision: ProfileBindingDecision): Boolean {
            decisions += decision
            onDecision?.invoke(decision)
            return true
        }

        override fun sendStatus(status: com.lagradost.cloudstream3.lanlink.wire.HandoffStatus): Boolean {
            statuses += status
            return true
        }
    }

    private class IdQueue(vararg ids: String) {
        private val values = ids.toList()
        private var index = 0
        fun next(): String = values[index++ % values.size]
    }

    private fun phoneSession(
        peer: String = TV_ID,
        localDeviceId: String = PHONE_ID,
        token: String = "session-token-1",
        generation: Long = 1L,
        pinned: Boolean = true,
        authenticated: Boolean = true,
        playGranted: Boolean = true,
        eligible: Boolean = true,
        authorized: Boolean = true,
        profile: ProfileSnapshot = ProfileSnapshot(2, "Phone Profile"),
        deviceName: String = "Pixel 9",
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
        localDeviceName = deviceName,
    )

    private fun tvSession(
        peer: String = PHONE_ID,
        localDeviceId: String = TV_ID,
        token: String = "session-token-1",
        generation: Long = 1L,
        pinned: Boolean = true,
        authenticated: Boolean = true,
        playGranted: Boolean = true,
        eligible: Boolean = true,
        authorized: Boolean = true,
        profile: ProfileSnapshot = ProfileSnapshot(4, "Living Room Profile"),
        deviceName: String = "Living Room TV",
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
        localDeviceName = deviceName,
    )

    private fun phoneRuntime(
        fixture: Fixture,
        ids: IdQueue = IdQueue(id1, id2),
    ) = TvLinkProfileConsent(
        role = ProfileConsentRole.PHONE,
        store = fixture.store,
        transport = fixture.transport,
        newBindingId = { ids.next() },
    )

    private fun tvRuntime(
        fixture: Fixture,
        ids: IdQueue = IdQueue(id1, id2),
    ) = TvLinkProfileConsent(
        role = ProfileConsentRole.TV,
        store = fixture.store,
        transport = fixture.transport,
        newBindingId = { ids.next() },
    )

    private fun offer(requestId: String = "request-1") = ProfileBindingOffer(
        requestId = requestId,
        phoneAccountKeyIndex = 2,
        phoneProfileName = "Phone Profile",
        phoneName = "Pixel 9",
    )

    private fun fullApprove(
        phoneFixture: Fixture,
        tvFixture: Fixture,
        requestId: String = "request-1",
        bindingId: String = id1,
        phoneCtx: ProfileBindingSessionContext = phoneSession(),
        tvCtx: ProfileBindingSessionContext = tvSession(),
    ): Pair<TvLinkProfileConsent, TvLinkProfileConsent> {
        val phone = phoneRuntime(phoneFixture, IdQueue(bindingId))
        val tv = tvRuntime(tvFixture, IdQueue(bindingId))
        var callbacks = 0
        assertTrue(phone.startPhoneConsent(requestId, phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        val sentOffer = phoneFixture.transport.offers.last()
        assertTrue(tv.onOffer(sentOffer, tvCtx))
        val quote = tvFixture.transport.quotes.last()
        assertTrue(phone.onQuote(quote, phoneCtx))
        assertTrue(tv.onTvPromptVisible(requestId))
        assertTrue(phone.onPhoneAllow(requestId, phoneCtx))
        val phoneDecision = phoneFixture.transport.decisions.last()
        assertTrue(tv.onPhoneDecision(phoneDecision, tvCtx))
        assertTrue(tv.onTvOk(requestId, tvCtx))
        val ack = tvFixture.transport.decisions.last()
        assertTrue(ack.approved)
        assertTrue(phone.onTvDecision(ack, phoneCtx))
        assertEquals(1, callbacks)
        return phone to tv
    }

    @Test
    fun binding_offer_requires_pinned_authenticated_eligible_host() {
        val tvFixture = Fixture()
        val tv = tvRuntime(tvFixture)
        val invalidSessions = listOf(
            tvSession(pinned = false),
            tvSession(authenticated = false),
            tvSession(playGranted = false),
            tvSession(eligible = false),
            tvSession(authorized = false),
            tvSession(profile = ProfileSnapshot(4, "Living Room Profile", locked = true)),
        )
        invalidSessions.forEachIndexed { index, context ->
            assertFalse("invalid TV context $index must reject offer", tv.onOffer(offer("request-$index"), context))
            assertTrue("invalid TV context $index must not send quote", tvFixture.transport.quotes.isEmpty())
            assertNull(tvFixture.store.bindingFor(PHONE_ID))
            assertFalse(tv.state.value is ProfileBindingConsentUiState.Prompt)
        }

        val phoneFixture = Fixture()
        val phone = phoneRuntime(phoneFixture)
        val invalidPhone = listOf(
            phoneSession(pinned = false),
            phoneSession(authenticated = false),
            phoneSession(playGranted = false),
            phoneSession(eligible = false),
            phoneSession(authorized = false),
            phoneSession(profile = ProfileSnapshot(2, "Phone Profile", locked = true)),
        )
        invalidPhone.forEachIndexed { index, context ->
            assertFalse(phone.startPhoneConsent(
                "phone-request-$index",
                context.localProfile ?: ProfileSnapshot(2, "Phone Profile"),
                context,
            ) { })
            assertTrue(phoneFixture.transport.offers.isEmpty())
            assertNull(phoneFixture.store.bindingFor(TV_ID))
        }
    }

    @Test
    fun binding_quote_and_decision_require_visible_phone_allow_and_tv_ok() {
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        val phone = phoneRuntime(phoneFixture, IdQueue(id1))
        val tv = tvRuntime(tvFixture, IdQueue(id1))
        val phoneCtx = phoneSession()
        val tvCtx = tvSession()

        assertTrue(phone.startPhoneConsent("request-1", phoneCtx.localProfile!!, phoneCtx) { })
        val sentOffer = phoneFixture.transport.offers.single()
        assertTrue(tv.onOffer(sentOffer, tvCtx))
        val quote = tvFixture.transport.quotes.single()
        assertEquals(id1, quote.bindingId)
        assertTrue(tv.state.value is ProfileBindingConsentUiState.Prompt)
        // Phone cannot allow before receiving quote.
        assertFalse(phone.onPhoneAllow("request-1", phoneCtx))
        assertTrue(phone.onQuote(quote, phoneCtx))
        val phonePrompt = (phone.state.value as ProfileBindingConsentUiState.Prompt).prompt
        assertEquals("Play as Phone Profile on Living Room TV, profile Living Room Profile?", phonePrompt.text)

        // Local OK without visible TV prompt or without phone approval neither stores nor acks.
        assertFalse(tv.onTvOk("request-1", tvCtx))
        assertTrue(tv.onTvPromptVisible("request-1"))
        assertTrue(tv.onTvOk("request-1", tvCtx))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))
        assertTrue(tvFixture.transport.decisions.none { it.approved })
        assertNull(phoneFixture.store.bindingFor(TV_ID))

        // Phone Allow alone is not enough either; both durable stores happen only after TV OK.
        assertTrue(phone.onPhoneAllow("request-1", phoneCtx))
        assertNull(phoneFixture.store.bindingFor(TV_ID))
        val phoneDecision = phoneFixture.transport.decisions.single()
        assertTrue(phoneDecision.approved)
        assertEquals(id1, phoneDecision.bindingId)
        assertTrue(tv.onPhoneDecision(phoneDecision, tvCtx))
        assertEquals(id1, tvFixture.store.bindingFor(PHONE_ID)?.bindingId)
        val ack = tvFixture.transport.decisions.last()
        assertTrue(ack.approved)
        assertEquals(id1, ack.bindingId)
        assertTrue(phone.onTvDecision(ack, phoneCtx))
        assertEquals(id1, phoneFixture.store.bindingFor(TV_ID)?.bindingId)
    }

    @Test
    fun binding_approved_persists_matching_binding_id_on_both_sides() {
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        var callbackRequest: String? = null
        val phone = phoneRuntime(phoneFixture, IdQueue(id1))
        val tv = tvRuntime(tvFixture, IdQueue(id1))
        val phoneCtx = phoneSession()
        val tvCtx = tvSession()

        assertTrue(phone.startPhoneConsent("request-1", phoneCtx.localProfile!!, phoneCtx) {
            callbackRequest = it
        })
        assertTrue(tv.onOffer(phoneFixture.transport.offers.single(), tvCtx))
        val quote = tvFixture.transport.quotes.single()
        assertTrue(phone.onQuote(quote, phoneCtx))
        assertTrue(tv.onTvPromptVisible("request-1"))
        assertTrue(tv.onTvOk("request-1", tvCtx))
        assertTrue(phone.onPhoneAllow("request-1", phoneCtx))
        assertTrue(tv.onPhoneDecision(phoneFixture.transport.decisions.single(), tvCtx))
        // TV persisted before its approved ack is sent.
        assertEquals(id1, tvFixture.store.bindingFor(PHONE_ID)?.bindingId)
        val ack = tvFixture.transport.decisions.last()
        assertTrue(ack.approved)
        assertEquals(id1, ack.bindingId)
        assertTrue(phone.onTvDecision(ack, phoneCtx))

        val savedPhone = phoneFixture.store.bindingFor(TV_ID)
        val savedTv = tvFixture.store.bindingFor(PHONE_ID)
        assertNotNull(savedPhone)
        assertNotNull(savedTv)
        assertEquals(id1, savedPhone!!.bindingId)
        assertEquals(id1, savedTv!!.bindingId)
        assertEquals("Phone Profile", savedPhone.phoneProfileName)
        assertEquals("Living Room Profile", savedTv.tvProfileName)
        assertEquals("request-1", callbackRequest)
        assertEquals(ProfileBindingConsentUiState.Idle, phone.state.value)
    }

    @Test
    fun binding_cancel_decline_or_pin_stores_nothing_and_never_approves_implicitly() {
        // Phone cancel after quote.
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        val phone = phoneRuntime(phoneFixture, IdQueue(id1))
        val tv = tvRuntime(tvFixture, IdQueue(id1))
        val phoneCtx = phoneSession()
        val tvCtx = tvSession()
        var callbacks = 0
        assertTrue(phone.startPhoneConsent("request-1", phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        assertTrue(tv.onOffer(phoneFixture.transport.offers.single(), tvCtx))
        assertTrue(phone.onQuote(tvFixture.transport.quotes.single(), phoneCtx))
        assertTrue(phone.onPhoneCancel("request-1", phoneCtx))
        assertFalse(phoneFixture.transport.decisions.last().approved)
        assertNull(phoneFixture.store.bindingFor(TV_ID))
        assertEquals(
            ProfileBindingConsentUiState.Status("Profile binding declined", "request-1"),
            phone.state.value,
        )
        assertTrue(tv.onPhoneDecision(phoneFixture.transport.decisions.last(), tvCtx))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))
        assertEquals(
            ProfileBindingConsentUiState.Status("Profile binding declined", "request-1"),
            tv.state.value,
        )
        assertEquals(0, callbacks)

        // TV cancel clears prompt and sends decline; no store/callback.
        val tvFixture2 = Fixture()
        val phoneFixture2 = Fixture()
        val tv2 = tvRuntime(tvFixture2, IdQueue(id1))
        val phone2 = phoneRuntime(phoneFixture2, IdQueue(id1))
        assertTrue(phone2.startPhoneConsent("request-2", phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        assertTrue(tv2.onOffer(phoneFixture2.transport.offers.single(), tvCtx))
        assertTrue(tv2.onTvPromptVisible("request-2"))
        assertTrue(tv2.onTvCancel("request-2", tvCtx))
        assertFalse(tv2.state.value is ProfileBindingConsentUiState.Prompt)
        assertFalse(tvFixture2.transport.decisions.last().approved)
        assertNull(tvFixture2.store.bindingFor(PHONE_ID))
        assertNull(phoneFixture2.store.bindingFor(TV_ID))

        // PIN-locked TV/offers excluded with exact message, no quote/prompt/store.
        val lockedTvFixture = Fixture()
        val lockedTv = tvRuntime(lockedTvFixture)
        assertFalse(lockedTv.onOffer(offer("request-pin"), tvSession(profile = ProfileSnapshot(4, "Living Room Profile", locked = true))))
        assertEquals(
            ProfileBindingConsentUiState.Status("PIN-locked profiles aren't supported", "request-pin"),
            lockedTv.state.value,
        )
        assertTrue(lockedTvFixture.transport.quotes.isEmpty())
        assertNull(lockedTvFixture.store.bindingFor(PHONE_ID))
        assertEquals(0, callbacks)
    }

    @Test
    fun binding_distinct_phone_tv_peer_keys_and_handoff_ref_bound_to_authenticated_phone() {
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        fullApprove(
            phoneFixture = phoneFixture,
            tvFixture = tvFixture,
            requestId = "request-1",
            bindingId = id1,
            phoneCtx = phoneSession(peer = TV_ID, localDeviceId = PHONE_ID),
            tvCtx = tvSession(peer = PHONE_ID, localDeviceId = TV_ID),
        )
        // Each device store is keyed by its remote peer id, not the shared local key.
        val phoneBinding = phoneFixture.store.bindingFor(TV_ID)
        val tvBinding = tvFixture.store.bindingFor(PHONE_ID)
        assertNotNull(phoneBinding)
        assertNotNull(tvBinding)
        assertEquals(TV_ID, phoneBinding!!.peerId)
        assertEquals(PHONE_ID, tvBinding!!.peerId)
        assertNull(phoneFixture.store.bindingFor(PHONE_ID))
        assertNull(tvFixture.store.bindingFor(TV_ID))

        val phoneCtx = phoneSession(peer = TV_ID, localDeviceId = PHONE_ID)
        val tvCtx = tvSession(peer = PHONE_ID, localDeviceId = TV_ID)
        val phone = phoneRuntime(phoneFixture)
        val tv = tvRuntime(tvFixture)
        val ref = phone.outgoingHandoffRef(phoneCtx)
        assertNotNull(ref)
        // Wire ref peerId is the trusted phone-local device id (TV's authenticated peer),
        // never the phone store's remote-TV key.
        assertEquals(PHONE_ID, ref!!.peerId)
        assertFalse(ref.peerId == TV_ID)
        assertEquals(2, ref.phoneAccountKeyIndex)
        assertEquals(4, ref.tvAccountKeyIndex)
        assertEquals(id1, ref.bindingId)

        assertEquals(ProfileGateOutcome.APPROVED, tv.authorizeExistingHandoff(ref, tvCtx).outcome)
        assertEquals(ProfileGateOutcome.APPROVED, phone.authorizeExistingHandoff(ref, phoneCtx).outcome)
        assertTrue(tv.state.value !is ProfileBindingConsentUiState.Prompt)
        assertTrue(phone.state.value !is ProfileBindingConsentUiState.Prompt)

        // Cross-peer wire values never select another authenticated phone's binding.
        assertTrue(tvFixture.store.recordApprovedBinding(
            "phone-2", "other-phone-request", id2,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("other-phone-request", true, id2),
            ProfileBindingDecision("other-phone-request", true, id2),
        ))
        val otherRef = ProfileBindingRef("phone-2", 2, 4, id2)
        assertEquals(
            ProfileGateOutcome.profile_mismatch,
            tv.authorizeExistingHandoff(otherRef, tvCtx).outcome,
        )
        assertEquals(
            ProfileGateOutcome.profile_mismatch,
            tv.authorizeExistingHandoff(ref.copy(peerId = TV_ID), tvCtx).outcome,
        )
        // The authenticated phone-1 session's binding and the other peer's entry are preserved.
        assertNotNull(tvFixture.store.bindingFor(PHONE_ID))
        assertNotNull(tvFixture.store.bindingFor("phone-2"))
        // Only a session actually authenticated as phone-2 matches phone-2's entry.
        assertEquals(
            ProfileGateOutcome.APPROVED,
            tv.authorizeExistingHandoff(otherRef, tvCtx.copy(authenticatedPeerId = "phone-2")).outcome,
        )
    }

    @Test
    fun binding_invalidated_on_profile_change_delete_or_lock() {
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        fullApprove(phoneFixture, tvFixture)
        val phone = phoneRuntime(phoneFixture)
        val tv = tvRuntime(tvFixture)
        val matchingRef = ProfileBindingRef(PHONE_ID, 2, 4, id1)

        // Already-approved matching binding is reusable without any TV prompt.
        assertEquals(
            ProfileGateOutcome.APPROVED,
            tv.authorizeExistingHandoff(matchingRef, tvSession()).outcome,
        )
        assertTrue(tv.state.value !is ProfileBindingConsentUiState.Prompt)
        assertEquals(
            ProfileGateOutcome.APPROVED,
            phone.authorizeExistingHandoff(matchingRef, phoneSession()).outcome,
        )
        assertTrue(phone.state.value !is ProfileBindingConsentUiState.Prompt)

        // Changed/deleted/locked local profiles delete the stored binding entry.
        assertFalse(phone.onLocalProfileChanged(TV_ID, ProfileSnapshot(2, "Phone Profile", locked = false)))
        assertNotNull(phoneFixture.store.bindingFor(TV_ID))
        assertTrue(phone.onLocalProfileChanged(TV_ID, ProfileSnapshot(2, "Changed Phone", locked = false)))
        assertNull(phoneFixture.store.bindingFor(TV_ID))
        assertTrue(phoneFixture.store.recordApprovedBinding(
            TV_ID, "re-add", id2,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("re-add", true, id2), ProfileBindingDecision("re-add", true, id2),
        ))
        assertTrue(phone.onLocalProfileChanged(TV_ID, ProfileSnapshot(2, "Phone Profile", locked = true)))
        assertNull(phoneFixture.store.bindingFor(TV_ID))
        assertTrue(phoneFixture.store.recordApprovedBinding(
            TV_ID, "re-add-2", id1,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("re-add-2", true, id1), ProfileBindingDecision("re-add-2", true, id1),
        ))
        assertTrue(phone.onLocalProfileChanged(TV_ID, null))
        assertNull(phoneFixture.store.bindingFor(TV_ID))

        assertTrue(tv.onLocalProfileChanged(PHONE_ID, ProfileSnapshot(4, "Changed TV", locked = false)))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))
        assertTrue(tvFixture.store.recordApprovedBinding(
            PHONE_ID, "re-add-tv", id2,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("re-add-tv", true, id2), ProfileBindingDecision("re-add-tv", true, id2),
        ))
        assertTrue(tv.onLocalProfileChanged(PHONE_ID, ProfileSnapshot(4, "Living Room Profile", locked = true)))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))

        // Different current profile in existing-handoff authorization also deletes binding.
        assertTrue(tvFixture.store.recordApprovedBinding(
            PHONE_ID, "re-add-tv2", id1,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("re-add-tv2", true, id1), ProfileBindingDecision("re-add-tv2", true, id1),
        ))
        assertEquals(
            ProfileGateOutcome.profile_mismatch,
            tv.authorizeExistingHandoff(matchingRef, tvSession(profile = ProfileSnapshot(4, "Different TV Profile"))).outcome,
        )
        assertNull(tvFixture.store.bindingFor(PHONE_ID))

        // Forgetting peer deletes binding.
        assertTrue(tvFixture.store.recordApprovedBinding(
            PHONE_ID, "forget", id1,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("forget", true, id1), ProfileBindingDecision("forget", true, id1),
        ))
        assertTrue(tv.forgetPeer(PHONE_ID))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))
    }

    @Test
    fun binding_session_replay_crosspeer_timeout_and_oneshot_autocontinue() {
        // One-shot automatic continuation + replay rejection after both durable persists.
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        val phone = phoneRuntime(phoneFixture, IdQueue(id1))
        val tv = tvRuntime(tvFixture, IdQueue(id1))
        val phoneCtx = phoneSession()
        val tvCtx = tvSession()
        var callbacks = 0
        var callbackRequest: String? = null
        assertTrue(phone.startPhoneConsent("request-1", phoneCtx.localProfile!!, phoneCtx) {
            callbacks++
            callbackRequest = it
        })
        assertTrue(tv.onOffer(phoneFixture.transport.offers.single(), tvCtx))
        val quote = tvFixture.transport.quotes.single()
        assertTrue(phone.onQuote(quote, phoneCtx))
        assertTrue(tv.onTvPromptVisible("request-1"))
        assertTrue(tv.onTvOk("request-1", tvCtx))
        assertTrue(phone.onPhoneAllow("request-1", phoneCtx))
        val phoneDecision = phoneFixture.transport.decisions.single()
        assertTrue(tv.onPhoneDecision(phoneDecision, tvCtx))
        val ack = tvFixture.transport.decisions.last()
        assertTrue(phone.onTvDecision(ack, phoneCtx))
        assertEquals(1, callbacks)
        assertEquals("request-1", callbackRequest)

        // Repeated/replayed decisions and quote cannot approve or re-fire callback.
        assertFalse(tv.onPhoneDecision(phoneDecision, tvCtx))
        assertFalse(tv.onTvOk("request-1", tvCtx))
        assertFalse(phone.onTvDecision(ack, phoneCtx))
        assertFalse(phone.onPhoneAllow("request-1", phoneCtx))
        assertFalse(phone.onQuote(quote, phoneCtx))
        assertEquals(1, callbacks)
        assertEquals(id1, phoneFixture.store.bindingFor(TV_ID)?.bindingId)
        assertEquals(id1, tvFixture.store.bindingFor(PHONE_ID)?.bindingId)

        // Cross-peer / stale-session decision cannot approve TV.
        val tvFixture2 = Fixture()
        val phoneFixture2 = Fixture()
        val tv2 = tvRuntime(tvFixture2, IdQueue(id2))
        val phone2 = phoneRuntime(phoneFixture2, IdQueue(id2))
        assertTrue(phone2.startPhoneConsent("request-2", phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        assertTrue(tv2.onOffer(phoneFixture2.transport.offers.single(), tvCtx))
        val quote2 = tvFixture2.transport.quotes.single()
        assertTrue(phone2.onQuote(quote2, phoneCtx))
        assertTrue(tv2.onTvPromptVisible("request-2"))
        assertTrue(phone2.onPhoneAllow("request-2", phoneCtx))
        val phoneDecision2 = phoneFixture2.transport.decisions.single()
        // Cross-peer.
        assertFalse(tv2.onPhoneDecision(phoneDecision2, tvCtx.copy(authenticatedPeerId = "phone-b")))
        assertNull(tvFixture2.store.bindingFor(PHONE_ID))
        assertFalse(tv2.state.value is ProfileBindingConsentUiState.Prompt)
        // Stale session generation on phone ack.
        assertTrue(tvFixture2.store.recordApprovedBinding(
            PHONE_ID, "request-2", id2,
            ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"),
            ProfileBindingDecision("request-2", true, id2), ProfileBindingDecision("request-2", true, id2),
        ))
        assertFalse(phone2.onTvDecision(
            ProfileBindingDecision("request-2", true, id2),
            phoneCtx.copy(sessionGeneration = 2L),
        ))
        assertFalse(phone2.state.value is ProfileBindingConsentUiState.Prompt)
        assertEquals(1, callbacks)

        // Consent timeout is 60 s and separate from the 10 s play-start timeout.
        var now = 1_000L
        val timeoutFixture = Fixture()
        val timeoutPhone = TvLinkProfileConsent(
            role = ProfileConsentRole.PHONE,
            store = timeoutFixture.store,
            transport = timeoutFixture.transport,
            newBindingId = { id1 },
            clockMillis = { now },
        )
        val tvTimeoutFixture = Fixture()
        val timeoutTv = TvLinkProfileConsent(
            role = ProfileConsentRole.TV,
            store = tvTimeoutFixture.store,
            transport = tvTimeoutFixture.transport,
            newBindingId = { id1 },
            clockMillis = { now },
        )
        var timeoutCallbacks = 0
        assertTrue(timeoutPhone.startPhoneConsent("timeout-request", phoneCtx.localProfile!!, phoneCtx) {
            timeoutCallbacks++
        })
        assertTrue(timeoutTv.onOffer(timeoutFixture.transport.offers.single(), tvCtx))
        assertTrue(timeoutPhone.onQuote(tvTimeoutFixture.transport.quotes.single(), phoneCtx))
        assertTrue(timeoutTv.onTvPromptVisible("timeout-request"))
        assertEquals(10_000L, PROFILE_PLAY_START_TIMEOUT_MS)
        assertFalse(timeoutPhone.checkTimeout(now + 10_000L))
        assertFalse(timeoutTv.checkTimeout(now + 10_000L))
        assertTrue(timeoutPhone.checkTimeout(now + PROFILE_CONSENT_TIMEOUT_MS))
        assertTrue(timeoutTv.checkTimeout(now + PROFILE_CONSENT_TIMEOUT_MS))
        assertEquals(
            ProfileBindingConsentUiState.Status("Profile consent timed out", "timeout-request"),
            timeoutPhone.state.value,
        )
        assertEquals(
            ProfileBindingConsentUiState.Status("Profile consent timed out", "timeout-request"),
            timeoutTv.state.value,
        )
        assertNull(timeoutFixture.store.bindingFor(TV_ID))
        assertNull(tvTimeoutFixture.store.bindingFor(PHONE_ID))
        assertEquals(0, timeoutCallbacks)
        assertFalse(timeoutPhone.checkTimeout(now + PROFILE_CONSENT_TIMEOUT_MS + 1_000L))
    }

    @Test
    fun binding_failed_write_reports_clear_error_and_reconsents_without_repair_ui() {
        val phoneFixture = Fixture()
        val tvFixture = Fixture()
        val phone = phoneRuntime(phoneFixture, IdQueue(id1, id2))
        val tv = tvRuntime(tvFixture, IdQueue(id1, id2))
        val phoneCtx = phoneSession()
        val tvCtx = tvSession()
        var callbacks = 0
        assertTrue(phone.startPhoneConsent("request-1", phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        assertTrue(tv.onOffer(phoneFixture.transport.offers.single(), tvCtx))
        assertTrue(phone.onQuote(tvFixture.transport.quotes.single(), phoneCtx))
        assertTrue(tv.onTvPromptVisible("request-1"))
        assertTrue(tv.onTvOk("request-1", tvCtx))
        assertTrue(phone.onPhoneAllow("request-1", phoneCtx))
        val phoneDecision = phoneFixture.transport.decisions.single()

        // Inject store write failure via private pending path in temp dir only.
        val pending = File(tvFixture.dir, ProfileBindingStore.FILE_NAME + ".new")
        assertTrue(pending.mkdir())
        assertFalse(tv.onPhoneDecision(phoneDecision, tvCtx))
        assertNull(tvFixture.store.bindingFor(PHONE_ID))
        assertEquals(
            ProfileBindingConsentUiState.Status("Couldn't save profile binding", "request-1"),
            tv.state.value,
        )
        // No approved ack on failed write; phone receives decline, clears, no callback.
        val tvDecisions = tvFixture.transport.decisions
        assertTrue(tvDecisions.none { it.approved })
        assertFalse(tvDecisions.last().approved)
        assertTrue(phone.onTvDecision(tvDecisions.last(), phoneCtx))
        assertNull(phoneFixture.store.bindingFor(TV_ID))
        assertEquals(
            ProfileBindingConsentUiState.Status("Profile binding declined", "request-1"),
            phone.state.value,
        )
        assertEquals(0, callbacks)

        // Next explicit both-approved consent uses a fresh atomic file and new random id.
        assertTrue(phone.startPhoneConsent("request-2", phoneCtx.localProfile!!, phoneCtx) { callbacks++ })
        assertTrue(tv.onOffer(phoneFixture.transport.offers.last(), tvCtx))
        val quote2 = tvFixture.transport.quotes.last()
        assertEquals(id2, quote2.bindingId)
        assertTrue(phone.onQuote(quote2, phoneCtx))
        assertTrue(tv.onTvPromptVisible("request-2"))
        assertTrue(tv.onTvOk("request-2", tvCtx))
        assertTrue(phone.onPhoneAllow("request-2", phoneCtx))
        assertTrue(tv.onPhoneDecision(phoneFixture.transport.decisions.last(), tvCtx))
        val ack2 = tvFixture.transport.decisions.last()
        assertTrue(ack2.approved)
        assertEquals(id2, ack2.bindingId)
        assertTrue(phone.onTvDecision(ack2, phoneCtx))
        assertEquals(1, callbacks)
        assertEquals(id2, phoneFixture.store.bindingFor(TV_ID)?.bindingId)
        assertEquals(id2, tvFixture.store.bindingFor(PHONE_ID)?.bindingId)
    }
}
