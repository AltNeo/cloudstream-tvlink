package com.lagradost.cloudstream3.tvlink

/** All operations belong to the same serialized receiver dispatch owner. */
internal interface ReceiverDispatchAuthorization {
    fun startAuthorization(): Any
    fun registerAuthenticatedSession(authorization: Any, session: Any, peerId: String)
    fun closeSession(session: Any)
    fun fenceAuthorization()
    fun retainedSessionCountForTest(): Int
    fun dispatch(session: Any, action: () -> Unit): Boolean
}
