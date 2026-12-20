package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverDispatchAuthorizationTest {
    @Test
    fun receiver_dispatch_rejects_unauthenticated_session() {
        val fixture = Fixture()
        fixture.register()
        assertFalse(fixture.gate.dispatch(Any()) { fixture.handled++ })
        fixture.allow("TVLINK-RED:receiver_dispatch_rejects_unauthenticated_session")
    }

    @Test
    fun receiver_dispatch_rejects_session_after_account_fence() {
        val fixture = Fixture()
        fixture.register()
        fixture.allow("TVLINK-RED:receiver_dispatch_rejects_session_after_account_fence")
        fixture.gate.fenceAuthorization()
        fixture.deny()
        fixture.gate.startAuthorization()
        fixture.deny()
    }

    @Test
    fun receiver_dispatch_rejects_forgotten_peer() {
        val fixture = Fixture()
        fixture.register()
        fixture.allow("TVLINK-RED:receiver_dispatch_rejects_forgotten_peer")
        fixture.pins.remove("tv-1")
        fixture.deny()
    }

    @Test
    fun receiver_dispatch_rejects_pairing_only_unpinned_peer() {
        val fixture = Fixture()
        fixture.register()
        fixture.allow("TVLINK-RED:receiver_dispatch_rejects_pairing_only_unpinned_peer")
        val pairing = Any()
        fixture.gate.registerAuthenticatedSession(fixture.authorization, pairing, "pairing-only")
        assertFalse(fixture.gate.dispatch(pairing) { fixture.handled++ })
        assertEquals(1, fixture.handled)
    }

    @Test
    fun receiver_dispatch_rejects_late_registration_after_fence() {
        val fixture = Fixture()
        fixture.register()
        fixture.allow("TVLINK-RED:receiver_dispatch_rejects_late_registration_after_fence")
        fixture.gate.fenceAuthorization()
        fixture.register()
        fixture.deny()
        fixture.gate.startAuthorization()
        fixture.register()
        fixture.deny()
    }

    @Test
    fun receiver_dispatch_cannot_revive_closed_session_after_reauthorization() {
        val fixture = Fixture()
        fixture.register()
        fixture.allow("TVLINK-RED:receiver_dispatch_cannot_revive_closed_session_after_reauthorization")
        fixture.gate.closeSession(fixture.session)
        fixture.gate.startAuthorization()
        fixture.deny()
    }

    @Test
    fun receiver_dispatch_resumes_for_fresh_authorization_after_fence() {
        val fixture = Fixture()
        fixture.register()
        fixture.gate.fenceAuthorization()
        fixture.deny()

        val current = fixture.gate.startAuthorization()
        val replacement = Any()
        fixture.gate.registerAuthenticatedSession(current, replacement, "tv-1")
        fixture.deny()
        assertTrue(
            "TVLINK-RED:receiver_dispatch_resumes_for_fresh_authorization_after_fence",
            fixture.gate.dispatch(replacement) { fixture.handled++ },
        )
        assertEquals(1, fixture.handled)
    }

    @Test
    fun receiver_dispatch_fence_denies_nested_dispatch() {
        val fixture = Fixture()
        fixture.register()
        assertTrue("TVLINK-RED:receiver_dispatch_fence_denies_nested_dispatch", fixture.gate.dispatch(fixture.session) {
            fixture.handled++
            fixture.gate.fenceAuthorization()
            fixture.deny()
        })
        assertEquals(1, fixture.handled)
    }

    private class Fixture {
        val pins = mutableSetOf("tv-1")
        val gate = receiverDispatchAuthorization(pins::contains)
        val authorization = gate.startAuthorization()
        val session = Any()
        var handled = 0

        fun register() = gate.registerAuthenticatedSession(authorization, session, "tv-1")

        fun allow(marker: String) {
            val before = handled
            assertTrue(marker, gate.dispatch(session) { handled++ })
            assertEquals(before + 1, handled)
        }

        fun deny() {
            val before = handled
            assertFalse(gate.dispatch(session) { handled++ })
            assertEquals(before, handled)
        }
    }
}
