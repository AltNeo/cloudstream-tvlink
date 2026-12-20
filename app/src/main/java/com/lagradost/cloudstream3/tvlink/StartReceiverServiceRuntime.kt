package com.lagradost.cloudstream3.tvlink

import java.io.IOException

internal fun <T : Any> startReceiverServiceRuntime(
    create: () -> T?,
    start: (T) -> Unit,
    stopService: () -> Unit,
    publishError: (IOException) -> Unit,
): T? {
    val runtime = try {
        create()
    } catch (failure: Throwable) {
        stopService()
        publishError(
            failure as? IOException
                ?: IOException("TV Link receiver runtime is unavailable", failure),
        )
        return null
    }
    if (runtime == null) {
        stopService()
        publishError(IOException("TV Link receiver runtime is unavailable"))
        return null
    }
    start(runtime)
    return runtime
}
