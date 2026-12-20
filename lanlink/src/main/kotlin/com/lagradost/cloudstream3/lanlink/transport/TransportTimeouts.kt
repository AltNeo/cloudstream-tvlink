package com.lagradost.cloudstream3.lanlink.transport

/** One budget shared by TCP establishment and the authenticated handshake. */
val TRANSPORT_HANDSHAKE_TIMEOUT_NANOS: Long
    get() = throw NotImplementedError("TVLINK-RED:tcp_and_lanlink_share_handshake_budget")
