package com.lagradost.cloudstream3.tvlink

import java.io.IOException

internal fun <T : Any> startReceiverServiceRuntime(
    create: () -> T?,
    start: (T) -> Unit,
    stopService: () -> Unit,
    publishError: (IOException) -> Unit,
): T? = throw NotImplementedError("TVLINK-RED:receiver_service_stops_and_reports_when_runtime_is_missing")
