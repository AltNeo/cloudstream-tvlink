package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessMainAuthorizationTest {
    private val flag = ProcessMainAuthorization()

    @Test
    fun same_process_settings_return_gets_new_token_and_old_token_is_rejected() {
        val auth = receiverLiveAuthorization()
        auth.authorizeMain() // Main authorizes
        flag.granted()
        val preHome = auth.current()!!
        auth.fence() // plain background stop fences but does not clear the flag
        assertNull(auth.current())
        assertTrue(flag.shouldReauthorizeSettings(accountAuthorized = true, currentAuthorization = auth.current()))
        auth.authorizeMain()
        val fresh = auth.current()!!
        assertEquals(null, auth.admit(preHome) { "stale" })
        assertEquals("ok", auth.admit(fresh) { "ok" })
    }

    @Test
    fun cold_settings_stays_fenced() {
        assertFalse(flag.shouldReauthorizeSettings(true, null))
    }

    @Test
    fun selector_or_account_change_then_back_out_stays_fenced() {
        flag.granted()
        flag.cleared() // fenceReceiverAuthorization on selector created/started or account change
        assertFalse(flag.shouldReauthorizeSettings(true, null))
    }

    @Test
    fun locked_account_stays_fenced() {
        flag.granted()
        assertFalse(flag.shouldReauthorizeSettings(false, null))
    }

    @Test
    fun existing_current_authorization_is_not_replaced() {
        flag.granted()
        assertFalse(flag.shouldReauthorizeSettings(true, Any()))
    }
}
