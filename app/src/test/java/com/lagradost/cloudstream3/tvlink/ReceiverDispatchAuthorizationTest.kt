package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverDispatchAuthorizationTest {
    @Test
    fun receiver_dispatch_rejects_unauthenticated_session() {
        val gate = receiverDispatchAuthorization()
        val authenticated = Any()
        val other = Any()
        var handled = 0
        gate.registerAuthenticatedSession(authenticated)
        assertFalse(gate.dispatch(authenticated) { handled++ })
        gate.startAuthorization()
        assertFalse(gate.dispatch(authenticated) { handled++ })
        gate.registerAuthenticatedSession(authenticated)
        assertFalse(gate.dispatch(other) { handled++ })
        assertTrue(gate.dispatch(authenticated) { handled++ })
        assertEquals(1, handled)
        gate.closeSession(authenticated)
        assertFalse(gate.dispatch(authenticated) { handled++ })
        assertEquals(1, handled)
    }

    @Test
    fun receiver_dispatch_rejects_session_after_account_fence() {
        val gate = receiverDispatchAuthorization()
        val old = Any()
        val current = Any()
        var handled = 0
        gate.startAuthorization()
        gate.registerAuthenticatedSession(old)
        assertTrue(gate.dispatch(old) { handled++ })
        gate.fenceAuthorization()
        assertFalse(gate.dispatch(old) { handled++ })
        gate.startAuthorization()
        gate.registerAuthenticatedSession(current)
        assertFalse(gate.dispatch(old) { handled++ })
        assertTrue(gate.dispatch(current) { handled++ })
        gate.startAuthorization()
        assertFalse(gate.dispatch(current) { handled++ })
        assertEquals(2, handled)
    }
}
