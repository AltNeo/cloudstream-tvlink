package com.lagradost.cloudstream3.tvlink

/**
 * In-memory, process-local record that an upstream-authorized Main (or an account hand-off) has
 * authorized the receiver in this process and no fence has happened since. Never persisted, so a
 * cold-restored Settings or a new process stays fenced. A plain background stop does not clear it.
 * Main-thread only.
 */
internal class ProcessMainAuthorization {
    private var authorized = false

    fun granted() {
        authorized = true
    }

    fun cleared() {
        authorized = false
    }

    /**
     * Settings coming back to the foreground in the same process may take a new authorization
     * only when nothing fenced since Main authorized, the account is unlocked and none is current.
     */
    fun shouldReauthorizeSettings(accountAuthorized: Boolean, currentAuthorization: Any?): Boolean =
        authorized && accountAuthorized && currentAuthorization == null
}
