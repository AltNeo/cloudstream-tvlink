package com.lagradost.cloudstream3.tvlink

import java.util.IdentityHashMap

private class ReceiverDispatchRegistration(
    val authorization: Any,
    val peerId: String,
)

internal fun receiverDispatchAuthorization(isPinned: (String) -> Boolean): ReceiverDispatchAuthorization =
    object : ReceiverDispatchAuthorization {
        private val lock = Any()
        private var currentAuthorization: Any? = null
        private var authorizationActive = false
        private val registrations = IdentityHashMap<Any, ReceiverDispatchRegistration>()

        override fun startAuthorization(): Any {
            val authorization = Any()
            synchronized(lock) {
                currentAuthorization = authorization
                authorizationActive = true
                registrations.clear()
            }
            return authorization
        }

        override fun registerAuthenticatedSession(authorization: Any, session: Any, peerId: String) {
            synchronized(lock) {
                if (!authorizationActive || currentAuthorization !== authorization) return
            }
            val pinned = isPinned(peerId)
            synchronized(lock) {
                if (!authorizationActive || currentAuthorization !== authorization) return
                if (!pinned) return
                registrations[session] = ReceiverDispatchRegistration(authorization, peerId)
            }
        }

        override fun closeSession(session: Any) {
            synchronized(lock) {
                registrations.remove(session)
            }
        }

        override fun fenceAuthorization() {
            synchronized(lock) {
                authorizationActive = false
                currentAuthorization = null
                registrations.clear()
            }
        }

        override fun retainedSessionCountForTest(): Int = synchronized(lock) { registrations.size }

        override fun dispatch(session: Any, action: () -> Unit): Boolean {
            val registration: ReceiverDispatchRegistration
            synchronized(lock) {
                if (!authorizationActive) return false
                registration = registrations[session] ?: return false
                if (registration.authorization !== currentAuthorization) return false
            }
            val pinned = isPinned(registration.peerId)
            synchronized(lock) {
                if (!authorizationActive) return false
                if (currentAuthorization !== registration.authorization) return false
                if (registrations[session] !== registration) return false
                if (!pinned) return false
                action()
                return true
            }
        }
    }
