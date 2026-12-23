package com.lagradost.cloudstream3.tvlink.handoff

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLaunchOperationTest {
    @Test
    fun ended_operation_can_never_begin_navigation() {
        val op = TvLaunchOperation()
        assertTrue(op.end())
        assertFalse(op.beginNavigation())
    }

    @Test
    fun deadline_losing_the_race_waits_for_navigation_result() {
        val op = TvLaunchOperation()
        assertTrue(op.beginNavigation())
        assertFalse(op.end())
        op.settle(true)
        assertTrue(op.awaitSettled())
    }

    @Test
    fun refused_navigation_settles_as_not_accepted() {
        val op = TvLaunchOperation()
        assertTrue(op.beginNavigation())
        op.settle(false)
        assertFalse(op.awaitSettled())
    }
}
