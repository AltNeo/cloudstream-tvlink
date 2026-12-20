package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverLiveAuthorizationTest {
    @Test
    fun receiver_cold_settings_cannot_authorize_an_admission() {
        val authorization = receiverLiveAuthorization()
        assertNull(authorization.current())
        authorization.authorizeMain()
        val open = requireNotNull(authorization.current())
        assertEquals("admitted", authorization.admit(open) { "admitted" })
    }

    @Test
    fun receiver_late_handshake_cannot_write_trust_after_fence_or_reauthorization() {
        val authorization = receiverLiveAuthorization()
        authorization.authorizeMain()
        val old = requireNotNull(authorization.current())
        authorization.fence()
        assertNull(authorization.current())
        assertNull(authorization.admit(old) { error("Fenced session wrote trust") })
        authorization.authorizeMain()
        val current = requireNotNull(authorization.current())
        assertNotSame(old, current)
        assertNull(authorization.admit(old) { error("Old session wrote trust") })
        assertEquals("admitted", authorization.admit(current) { "admitted" })
    }
}
