package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Single FIFO off-main lane for TV CW socket writes. Request tasks skip if their exact requestId
 * is no longer pending immediately before send; cancels are always sent for captured old ids.
 */
internal class ContinueWatchingOutboundLane(
    private val port: () -> ContinueWatchingTvPort?,
    private val isRequestPending: (String) -> Boolean,
    private val log: (String) -> Unit = {},
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-cw-send").apply { isDaemon = true }
    },
) {
    fun sendRequest(
        phone: CwLivePhone,
        request: ContinueWatchingRequest,
        onFailed: () -> Unit = {},
    ) {
        submit {
            if (!isRequestPending(request.requestId)) {
                log("cw-send skip=stale")
                return@submit
            }
            val sent = try {
                port()?.sendRequest(phone, request) == true
            } catch (_: Throwable) {
                false
            }
            if (sent) {
                log("cw-send result=ok")
            } else {
                log("cw-send result=failed")
                onFailed()
            }
        }
    }

    fun sendCancel(pending: CwPending) {
        submit {
            try {
                port()?.sendCancel(pending.phone, ContinueWatchingCancel(pending.requestId))
            } catch (_: Throwable) {
                log("cw-cancel result=failed")
            }
        }
    }

    private fun submit(task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: Throwable) {
            log("cw-send schedule=failed")
        }
    }
}
