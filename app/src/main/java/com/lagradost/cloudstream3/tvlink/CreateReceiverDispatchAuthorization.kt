package com.lagradost.cloudstream3.tvlink

internal fun receiverDispatchAuthorization(isPinned: (String) -> Boolean): ReceiverDispatchAuthorization =
    object : ReceiverDispatchAuthorization {
        override fun startAuthorization(): Any = Any()
        override fun registerAuthenticatedSession(authorization: Any, session: Any, peerId: String) = Unit
        override fun closeSession(session: Any) = Unit
        override fun fenceAuthorization() = Unit
        override fun dispatch(session: Any, action: () -> Unit): Boolean = false
    }
