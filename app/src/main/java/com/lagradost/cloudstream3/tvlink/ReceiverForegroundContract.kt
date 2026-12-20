package com.lagradost.cloudstream3.tvlink

internal enum class ReceiverHost {
    MAIN,
    SETTINGS,
    OTHER,
}

/** Drive this gate with main-thread lifecycle events and upstream account authorization. */
internal interface ReceiverForeground {
    fun started(instance: Any, host: ReceiverHost, authorized: Boolean)
    fun stopped(instance: Any)
    fun fenceAuthorization()
}
