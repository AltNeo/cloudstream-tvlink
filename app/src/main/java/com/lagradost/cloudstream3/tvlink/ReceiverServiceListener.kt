package com.lagradost.cloudstream3.tvlink

import java.io.IOException

/** Stop the owning receiver and deliver the terminal failure to its error sink. */
internal fun receiverServiceFailureHandler(
    stopReceiver: () -> Unit,
    publishError: (IOException) -> Unit,
): (IOException) -> Unit = throw NotImplementedError("TVLINK-RED:receiver_service_failure_stops_before_publishing_error")
