package com.lagradost.cloudstream3.tvlink

internal interface ReceiverLiveAuthorization {
    fun authorizeMain()
    fun current(): Any?
    fun fence()
    fun <T : Any> admit(authorization: Any, action: () -> T): T?
}
