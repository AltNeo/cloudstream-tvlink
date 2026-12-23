package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverAccountResumeTest {
    private var authorized = true
    private var eligibleStarted = true
    private var resumes = 0
    private val gate = ReceiverAccountResume({ authorized }, { eligibleStarted }, { resumes++ })

    @Test
    fun home_reopen_auto_forward_resumes_receiver_on_landing_settings() {
        val select = Any()
        // Launcher starts selection, upstream forwards straight to Main without ever starting it.
        gate.selectionCreated(select)
        gate.selectionDestroyed(select, finishing = true)
        assertEquals(1, resumes)
    }

    @Test
    fun resume_waits_for_eligible_activity_start() {
        eligibleStarted = false
        val select = Any()
        gate.selectionCreated(select)
        gate.selectionDestroyed(select, finishing = true)
        assertEquals(0, resumes)
        eligibleStarted = true
        gate.eligibleStarted()
        assertEquals(1, resumes)
        gate.eligibleStarted()
        assertEquals(1, resumes)
    }

    @Test
    fun picked_account_resumes_only_after_selection_screen_is_gone() {
        val select = Any()
        gate.selectionCreated(select)
        gate.selectionStarted(select)
        gate.accountSelected()
        assertEquals(0, resumes) // selection still visible
        gate.selectionDestroyed(select, finishing = true)
        assertEquals(1, resumes)
    }

    @Test
    fun still_fenced_when_selection_is_backed_out_or_unfinished() {
        val select = Any()
        gate.selectionCreated(select)
        gate.selectionStarted(select)
        gate.selectionDestroyed(select, finishing = true) // shown, no selection
        gate.eligibleStarted()
        assertEquals(0, resumes)

        val recreated = Any()
        gate.selectionCreated(recreated)
        gate.selectionDestroyed(recreated, finishing = false) // system teardown
        assertEquals(0, resumes)
    }

    @Test
    fun still_fenced_for_locked_or_missing_account() {
        authorized = false
        val select = Any()
        gate.selectionCreated(select)
        gate.selectionDestroyed(select, finishing = true)
        gate.accountSelected()
        authorized = true // unlocking later must not revive the stale hand-off
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun cold_settings_and_stopped_receiver_stay_fenced() {
        gate.eligibleStarted() // cold restore: no hand-off in this process
        assertEquals(0, resumes)
        eligibleStarted = false
        gate.accountSelected()
        gate.receiverStopped()
        eligibleStarted = true
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun new_selection_screen_voids_earlier_hand_off() {
        eligibleStarted = false
        gate.accountSelected()
        val select = Any()
        gate.selectionCreated(select)
        eligibleStarted = true
        gate.selectionStarted(select)
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }
}
