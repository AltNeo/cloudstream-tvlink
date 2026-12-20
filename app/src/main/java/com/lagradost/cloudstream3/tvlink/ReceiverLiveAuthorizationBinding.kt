package com.lagradost.cloudstream3.tvlink

internal fun receiverLiveAuthorization(): ReceiverLiveAuthorization =
    SynchronizedReceiverLiveAuthorization()

private class SynchronizedReceiverLiveAuthorization : ReceiverLiveAuthorization {
    private val lock = Any()
    private var currentAuthorization: Any? = null

    override fun authorizeMain() {
        synchronized(lock) {
            currentAuthorization = Any()
        }
    }

    override fun current(): Any? = synchronized(lock) { currentAuthorization }

    override fun fence() {
        synchronized(lock) {
            currentAuthorization = null
        }
    }

    override fun <T : Any> admit(authorization: Any, action: () -> T): T? =
        synchronized(lock) {
            if (currentAuthorization !== authorization) {
                null
            } else {
                action()
            }
        }
}
