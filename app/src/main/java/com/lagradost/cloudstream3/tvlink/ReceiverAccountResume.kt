package com.lagradost.cloudstream3.tvlink

/**
 * Re-authorizes the receiver after the user leaves account selection, even when the app lands on
 * Settings instead of MainActivity (Home, then reopen: the launcher starts account selection, which
 * fences, while the task resumes a started eligible activity).
 *
 * Authority is the account-selection hand-off in this process only:
 *  - [accountSelected]: upstream `DataStoreHelper.setAccount` ran (selected-account flow changed), or
 *  - a selection activity finished without ever starting, which upstream does only when it forwards
 *    straight to Main for an account already logged in during this process.
 * Nothing is persisted. It resumes only when no selection activity is alive, the selected account
 * is unlocked, and an eligible activity is started. Main-thread only.
 */
internal class ReceiverAccountResume(
    private val accountAuthorized: () -> Boolean,
    private val hasStartedEligible: () -> Boolean,
    private val resume: () -> Unit,
) {
    private val live = HashSet<Any>()
    private val everStarted = HashSet<Any>()
    private var pending = false

    fun selectionCreated(activity: Any) {
        live += activity
        pending = false // account selection fences; any earlier hand-off is void
    }

    fun selectionStarted(activity: Any) {
        live += activity
        everStarted += activity
        pending = false
    }

    fun selectionDestroyed(activity: Any, finishing: Boolean) {
        live -= activity
        val shown = everStarted.remove(activity)
        if (finishing && !shown) pending = true
        evaluate()
    }

    /** `setAccount` ran: the user (or upstream skip logic) selected an account. */
    fun accountSelected() {
        pending = true
        evaluate()
    }

    /** Call when an eligible activity starts, before its receiver gate is consulted. */
    fun eligibleStarted() = evaluate()

    /** The receiver stopped (last eligible host gone or fence). A later start needs a new hand-off. */
    fun receiverStopped() {
        pending = false
    }

    private fun evaluate() {
        if (!pending || live.isNotEmpty()) return
        if (!accountAuthorized()) {
            pending = false // locked or missing account never authorizes
            return
        }
        if (!hasStartedEligible()) return
        pending = false
        resume()
    }
}
