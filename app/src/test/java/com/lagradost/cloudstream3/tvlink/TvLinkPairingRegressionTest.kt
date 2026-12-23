package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkPairingRegressionTest {
    @Test
    fun scanner_result_waits_for_resumed_and_submits_once() {
        val gate = ScanResultGate()
        val delivered = mutableListOf<String>()
        val deliver = { uri: String -> delivered += uri }
        assertFalse("result before STARTED/RESUMED must wait", gate.onResult("cstvlink://pair?secret", false, deliver))
        assertFalse("STARTED is still not RESUMED", gate.onResult("duplicate", false, deliver))
        assertTrue("RESUMED flushes exactly the held result", gate.flush(deliver))
        assertEquals(listOf("cstvlink://pair?secret"), delivered)
        assertFalse("flush is one-shot", gate.flush(deliver))
        assertEquals(1, delivered.size)
    }

    @Test
    fun scanner_result_delivers_immediately_when_resumed_and_drops_after_destroy() {
        val gate = ScanResultGate()
        val delivered = mutableListOf<String>()
        val deliver = { uri: String -> delivered += uri }
        assertTrue(gate.onResult("cstvlink://pair?one", true, deliver))
        assertEquals(listOf("cstvlink://pair?one"), delivered)
        assertFalse(gate.onResult("cstvlink://pair?two", false, deliver))
        gate.drop()
        assertFalse(gate.flush(deliver))
        assertFalse(gate.onResult("cstvlink://pair?three", true, deliver))
        assertEquals(listOf("cstvlink://pair?one"), delivered)
    }

    @Test
    fun foreground_gate_ignores_initial_started_but_revokes_on_real_background_and_resumes() {
        val gate = TvLink.PhoneForegroundGate()
        val events = mutableListOf<String>()
        val onResume = { events += "resume" }
        val onBackground = { events += "background" }
        gate.update(false, onResume, onBackground) // CREATED -> STARTED before first resume
        assertTrue("initial STARTED must not revoke pairing", events.isEmpty())
        gate.update(true, onResume, onBackground)
        gate.update(true, onResume, onBackground)
        assertEquals(listOf("resume", "resume"), events)
        gate.update(false, onResume, onBackground)
        assertEquals(listOf("resume", "resume", "background"), events)
        gate.update(false, onResume, onBackground)
        assertEquals("duplicate STARTED/STOP must not revoke twice", 3, events.size)
    }

    @Test
    fun pairing_diagnostics_are_fixed_tokens_and_exception_class_only() {
        val old = TvLinkLog.sink
        val lines = mutableListOf<String>()
        TvLinkLog.sink = { lines += it }
        try {
            TvLinkPairingLog.phone("endpoint", "invalid")
            TvLinkPairingLog.phone("trust_rejected", "rejected")
            TvLinkPairingLog.phone("ack", "IllegalStateException")
            TvLinkPairingLog.tv("no_offer", "rejected")
            TvLinkPairingLog.tv("offer_expired", "expired")
            TvLinkPairingLog.tv("accepted", "ok")
        } finally { TvLinkLog.sink = old }
        assertEquals(
            listOf(
                "pairing role=phone stage=endpoint code=invalid",
                "pairing role=phone stage=trust_rejected code=rejected",
                "pairing role=phone stage=ack code=IllegalStateException",
                "pairing role=tv stage=no_offer code=rejected",
                "pairing role=tv stage=offer_expired code=expired",
                "pairing role=tv stage=accepted code=ok",
            ),
            lines,
        )
        assertTrue(lines.none { it.contains("192.0.2") || it.contains("secret") || it.contains("cstvlink://") })
    }
}
