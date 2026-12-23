package com.lagradost.cloudstream3.tvlink

/**
 * Re-authorizes the receiver after a fresh in-process account selection hand-off.
 *
 * Upstream evidence required:
 *  - `DataStoreHelper.setAccount` ran while an account-selection activity was alive
 *    ([accountSelected]), and
 *  - the selection activity finished after upstream navigation marked its process-local
 *    `hasLoggedIn` flag (or the flag transitioned false -> true during that activity), and
 *  - no selection activity is alive, the selected account is unlocked, and an eligible activity
 *    is started.
 *
 * A selector destroyed without ever starting is NOT treated as authorization by itself: an
 * activity can finish before onStart for reasons other than upstream navigation. Auto-forward
 * still works when upstream actually called `setAccount` (skip-selection path) or when Main starts
 * and the normal Main lifecycle authorizes it. Backed-out selections, teardown, PIN/missing
 * accounts and stale hand-offs stay fenced. Main-thread only.
 */
internal class ReceiverAccountResume(
    private val accountAuthorized: () -> Boolean,
    private val hasStartedEligible: () -> Boolean,
    private val resume: () -> Unit,
) {
    private class Selection(
        val fromMainOrEditing: Boolean,
        val loggedInAtCreate: Boolean,
    ) {
        var shown = false
    }

    private val live = HashMap<Any, Selection>()
    private var pending = false
    private var postDestroyHandoff = false

    fun selectionCreated(
        activity: Any,
        fromMainOrEditing: Boolean,
        loggedInAtCreate: Boolean,
    ) {
        live[activity] = Selection(fromMainOrEditing, loggedInAtCreate)
        pending = false
        postDestroyHandoff = false
    }

    fun selectionStarted(activity: Any) {
        val selection = live[activity] ?: return
        selection.shown = true
        // A visible selector voids any pre-start account flow; the user must pick an account.
        pending = false
        postDestroyHandoff = false
    }

    fun selectionDestroyed(activity: Any, finishing: Boolean, loggedInAfter: Boolean) {
        val selection = live.remove(activity) ?: return
        val transitioned = finishing && loggedInAfter && !selection.loggedInAtCreate
        val handoff = finishing && loggedInAfter &&
            (!selection.fromMainOrEditing || transitioned)
        if (!handoff) {
            pending = false
            postDestroyHandoff = false
            return
        }
        // Only a selector that was actually shown can arm a late setAccount flow; a never-started
        // activity relies on its upstream Main launch instead of a stale lifecycle hand-off.
        if (transitioned && selection.shown) postDestroyHandoff = true
        if (pending && live.isEmpty()) evaluate()
    }

    /** `setAccount` ran: upstream selected or updated the account in this process. */
    fun accountSelected() {
        if (live.isNotEmpty() || postDestroyHandoff) {
            pending = true
            postDestroyHandoff = false
            evaluate()
        }
    }

    /** Call when an eligible activity starts, before its receiver gate is consulted. */
    fun eligibleStarted() = evaluate()

    /** The receiver stopped (last eligible host gone or fence). A later start needs a new hand-off. */
    fun receiverStopped() {
        pending = false
        postDestroyHandoff = false
    }

    private fun evaluate() {
        if (!pending || live.isNotEmpty()) return
        if (!accountAuthorized()) {
            pending = false // locked or missing account never authorizes
            postDestroyHandoff = false
            return
        }
        if (!hasStartedEligible()) return
        pending = false
        postDestroyHandoff = false
        resume()
    }
}
