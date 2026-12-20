package com.lagradost.cloudstream3.tvlink

/** All operations belong to the same serialized receiver dispatch owner. */
internal interface ReceiverDispatchAuthorization {
    fun startAuthorization()
    fun registerAuthenticatedSession(session: Any)
    fun closeSession(session: Any)
    fun fenceAuthorization()
    fun dispatch(session: Any, action: () -> Unit): Boolean
}
