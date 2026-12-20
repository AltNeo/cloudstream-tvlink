package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReceiverForegroundTest {
    @Test
    fun receiver_ready_across_settings() {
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
    fun settings_cold_restore_restarts_receiver() {
        val recorder = Recorder()
        val settings = Any()
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = false)
        assertEquals(emptyList<String>(), recorder.events)

        val restoredSettings = Any()
        recorder.gate.started(restoredSettings, ReceiverHost.SETTINGS, authorized = true)
        assertEquals(listOf("start"), recorder.events)
    }

    @Test
    fun receiver_background_stops_within_deadline() {
        val recorder = Recorder()
        val main = Any()
        repeat(12) {
            recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
            assertEquals(1, recorder.activeReceivers)
            recorder.gate.stopped(main)
            assertEquals("stop", recorder.events.last())
            assertEquals(0, recorder.activeReceivers)
        }
        assertEquals(List(12) { listOf("start", "invalidate", "stop") }.flatten(), recorder.events)
    }

    @Test
    fun no_background_fgs_start() {
        val recorder = Recorder()
        recorder.gate.stopped(Any())
        assertEquals(emptyList<String>(), recorder.events)
        assertEquals(0, recorder.activeReceivers)
    }

    @Test
    fun receiver_ignores_other_host_even_when_authorized() {
        val recorder = Recorder()
        recorder.gate.started(Any(), ReceiverHost.OTHER, authorized = true)
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun receiver_rejects_unauthorized_main() {
        val recorder = Recorder()
        recorder.gate.started(Any(), ReceiverHost.MAIN, authorized = false)
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun receiver_stops_when_only_ineligible_hosts_remain() {
        for ((host, authorized) in listOf(ReceiverHost.SETTINGS to false, ReceiverHost.OTHER to true)) {
            val recorder = Recorder()
            val main = Any()
            recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
            recorder.gate.started(Any(), host, authorized)
            assertEquals(listOf("start"), recorder.events)

            recorder.gate.stopped(main)
            assertEquals(listOf("start", "invalidate", "stop"), recorder.events)
            assertEquals(0, recorder.activeReceivers)
        }
    }

    @Test
    fun receiver_fence_requires_fresh_authorized_start() {
        val recorder = Recorder()
        val main = Any()
        val settings = Any()
        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = true)

        recorder.gate.fenceAuthorization()
        assertEquals(listOf("start", "invalidate", "stop"), recorder.events)
        assertEquals(0, recorder.activeReceivers)
        recorder.gate.fenceAuthorization()
        recorder.gate.stopped(main)
        recorder.gate.stopped(settings)
        recorder.gate.started(settings, ReceiverHost.SETTINGS, authorized = false)
        assertEquals(listOf("start", "invalidate", "stop"), recorder.events)

        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        assertEquals(listOf("start", "invalidate", "stop", "start"), recorder.events)
    }

    @Test
    fun receiver_foreground_gate_rejects_calls_off_main_before_changing_state() {
        val recorder = Recorder()
        val main = Any()
        recorder.mainThread = false
        assertThrows(IllegalStateException::class.java) { recorder.gate.stopped(Any()) }
        assertThrows(IllegalStateException::class.java) {
            recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        }
        assertEquals(emptyList<String>(), recorder.events)
        recorder.mainThread = true
        recorder.gate.started(main, ReceiverHost.MAIN, authorized = true)
        recorder.mainThread = false
        assertThrows(IllegalStateException::class.java) { recorder.gate.stopped(main) }
        assertThrows(IllegalStateException::class.java) { recorder.gate.fenceAuthorization() }
        assertEquals(1, recorder.activeReceivers)
        recorder.mainThread = true
        recorder.gate.stopped(main)
        assertEquals(0, recorder.activeReceivers)
    }

    private class Recorder {
        val events = mutableListOf<String>()
        var activeReceivers = 0
        var mainThread = true
        val gate = receiverForeground(
            isMainThread = { mainThread },
            startReceiver = {
                activeReceivers++
                events += "start"
            },
            invalidatePairingOffer = { events += "invalidate" },
            stopReceiver = {
                activeReceivers--
                events += "stop"
            },
        )
    }
}
