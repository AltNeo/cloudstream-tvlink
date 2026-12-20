package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverForegroundTest {
    @Test
    fun receiver_stays_ready_across_overlapping_main_and_settings() {
        val recorder = Recorder()
        val main = Any()
        val settings = Any()

        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = true)
        recorder.gate.stopped(main)
        assertEquals(listOf("start"), recorder.events)

        recorder.gate.stopped(settings)
        recorder.gate.stopped(settings)
        assertEquals(listOf("start", "invalidate", "stop"), recorder.events)
    }

    @Test
    fun receiver_cold_settings_restore_requires_upstream_authorization() {
        val recorder = Recorder()
        val settings = Any()

        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = false)
        recorder.gate.started(Any(), ReceiverHost.OTHER, authorized = true)
        assertEquals(emptyList<String>(), recorder.events)
        recorder.gate.stopped(settings)

        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = true)
        assertEquals(listOf("start"), recorder.events)
    }

    @Test
    fun receiver_fence_ends_pairing_before_stop_and_requires_fresh_authorized_start() {
        val recorder = Recorder()
        val main = Any()
        val settings = Any()
        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = true)

        recorder.gate.fenceAuthorization()
        recorder.gate.fenceAuthorization()
        recorder.gate.stopped(main)
        recorder.gate.stopped(settings)
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = false)
        assertEquals(listOf("start", "invalidate", "stop"), recorder.events)

        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        assertEquals(listOf("start", "invalidate", "stop", "start"), recorder.events)
    }

    private class Recorder {
        val events = mutableListOf<String>()
        val gate = receiverForeground(
            startReceiver = { events += "start" },
            invalidatePairingOffer = { events += "invalidate" },
            stopReceiver = { events += "stop" },
        )
    }
}
