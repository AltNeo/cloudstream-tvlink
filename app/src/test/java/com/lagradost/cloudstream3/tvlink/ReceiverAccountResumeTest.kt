package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverAccountResumeTest {
    private var authorized = true
    private var eligibleStarted = true
    private var resumes = 0
    private val gate = ReceiverAccountResume({ authorized }, { eligibleStarted }, { resumes++ })

    @Test
    fun picked_account_resumes_on_landing_settings_only_after_selection_is_gone() {
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(select)
        gate.accountSelected()
        assertEquals(0, resumes) // selection still visible
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = true)
        assertEquals(1, resumes)
    }

    @Test
    fun auto_forward_without_account_selection_does_not_resume_from_lifecycle_alone() {
        val select = Any()
        // Already logged in in this process: upstream auto-forwards in onCreate.
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = true)
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = true)
        gate.eligibleStarted()
        assertEquals(0, resumes)

        // Even a false->true flag alone is not authority without setAccount.
        val fresh = Any()
        gate.selectionCreated(fresh, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionDestroyed(fresh, finishing = true, loggedInAfter = true)
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun late_account_selection_flow_after_shown_pick_resumes_but_auto_forward_does_not() {
        val shown = Any()
        gate.selectionCreated(shown, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(shown)
        gate.selectionDestroyed(shown, finishing = true, loggedInAfter = true)
        assertEquals(0, resumes)
        gate.accountSelected() // flow emission can arrive just after navigate/finish
        assertEquals(1, resumes)

        val auto = Any()
        gate.selectionCreated(auto, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionDestroyed(auto, finishing = true, loggedInAfter = true)
        gate.accountSelected() // never-shown auto-forward must not arm a later flow
        assertEquals(1, resumes)
    }

    @Test
    fun resume_waits_for_eligible_activity_start() {
        eligibleStarted = false
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(select)
        gate.accountSelected()
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = true)
        assertEquals(0, resumes)
        eligibleStarted = true
        gate.eligibleStarted()
        assertEquals(1, resumes)
        gate.eligibleStarted()
        assertEquals(1, resumes)
    }

    @Test
    fun still_fenced_when_selection_is_backed_out_or_unfinished() {
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(select)
        gate.accountSelected()
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = false) // backed out
        gate.eligibleStarted()
        assertEquals(0, resumes)
        gate.accountSelected()
        assertEquals(0, resumes)

        val recreated = Any()
        gate.selectionCreated(recreated, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(recreated)
        gate.accountSelected()
        gate.selectionDestroyed(recreated, finishing = false, loggedInAfter = true) // teardown
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun from_main_selection_needs_a_fresh_navigation_transition() {
        val alreadyLoggedIn = Any()
        gate.selectionCreated(alreadyLoggedIn, fromMainOrEditing = true, loggedInAtCreate = true)
        gate.selectionStarted(alreadyLoggedIn)
        gate.accountSelected()
        gate.selectionDestroyed(alreadyLoggedIn, finishing = true, loggedInAfter = true)
        assertEquals(0, resumes) // Main lifecycle remains responsible

        val fresh = Any()
        gate.selectionCreated(fresh, fromMainOrEditing = true, loggedInAtCreate = false)
        gate.selectionStarted(fresh)
        gate.accountSelected()
        gate.selectionDestroyed(fresh, finishing = true, loggedInAfter = true)
        assertEquals(1, resumes)
    }

    @Test
    fun still_fenced_for_locked_or_missing_account() {
        authorized = false
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(select)
        gate.accountSelected()
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = true)
        authorized = true // unlocking later must not revive the stale hand-off
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun cold_settings_and_stopped_receiver_stay_fenced() {
        gate.eligibleStarted() // cold restore: no hand-off in this process
        assertEquals(0, resumes)
        eligibleStarted = false
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(select)
        gate.accountSelected()
        gate.receiverStopped()
        gate.selectionDestroyed(select, finishing = true, loggedInAfter = true)
        eligibleStarted = true
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }

    @Test
    fun new_selection_screen_voids_earlier_hand_off() {
        eligibleStarted = false
        val first = Any()
        gate.selectionCreated(first, fromMainOrEditing = false, loggedInAtCreate = false)
        gate.selectionStarted(first)
        gate.accountSelected()
        gate.selectionDestroyed(first, finishing = true, loggedInAfter = true)
        assertEquals(0, resumes)
        val select = Any()
        gate.selectionCreated(select, fromMainOrEditing = false, loggedInAtCreate = false)
        eligibleStarted = true
        gate.selectionStarted(select)
        gate.eligibleStarted()
        assertEquals(0, resumes)
    }
}
