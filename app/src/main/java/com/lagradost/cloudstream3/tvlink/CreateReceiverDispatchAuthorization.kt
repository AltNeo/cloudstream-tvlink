package com.lagradost.cloudstream3.tvlink

import java.util.Collections
import java.util.IdentityHashMap

private class ReceiverDispatchRegistration(
    val authorization: Any,
    val peerId: String,
)

internal fun receiverDispatchAuthorization(isPinned: (String) -> Boolean): ReceiverDispatchAuthorization =
    object : ReceiverDispatchAuthorization {
        private var currentAuthorization: Any? = null
        private var authorizationActive = false
        private val registrations = IdentityHashMap<Any, ReceiverDispatchRegistration>()
        private val closedSessions = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        override fun startAuthorization(): Any {
            val authorization = Any()
            currentAuthorization = authorization
            authorizationActive = true
            registrations.clear()
            return authorization
        }

        override fun registerAuthenticatedSession(authorization: Any, session: Any, peerId: String) {
            if (!authorizationActive || currentAuthorization !== authorization) return
            if (session in closedSessions) return
            if (!isPinned(peerId)) return
            registrations[session] = ReceiverDispatchRegistration(authorization, peerId)
        }

        override fun closeSession(session: Any) {
            closedSessions.add(session)
            registrations.remove(session)
        }

        override fun fenceAuthorization() {
            authorizationActive = false
            currentAuthorization = null
            registrations.clear()
        }

        override fun retainedSessionCountForTest(): Int = registrations.size + closedSessions.size

        override fun dispatch(session: Any, action: () -> Unit): Boolean {
            if (!authorizationActive) return false
            val registration = registrations[session] ?: return false
            if (registration.authorization !== currentAuthorization) return false
            if (session in closedSessions) return false
            if (!isPinned(registration.peerId)) return false
            action()
            return true
        }
    }
