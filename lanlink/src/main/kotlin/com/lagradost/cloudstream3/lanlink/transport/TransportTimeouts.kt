package com.lagradost.cloudstream3.lanlink.transport

import java.util.concurrent.TimeUnit

/** One budget shared by TCP establishment and the authenticated handshake. */
val TRANSPORT_HANDSHAKE_TIMEOUT_NANOS: Long = TimeUnit.SECONDS.toNanos(5)
