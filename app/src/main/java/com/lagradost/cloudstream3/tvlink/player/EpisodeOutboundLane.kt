package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Single FIFO off-main lane for TV episode-nav socket writes. The tracker lock is never held
 * while writing: the lane checks pending state briefly, sends on its worker, and reports the
 * result back asynchronously. Cancels and requests are ordered on the same lane; requests whose
 * exact id is no longer pending are skipped, and stale results are dropped by the tracker.
 */
internal class EpisodeOutboundLane(
    private val log: (String) -> Unit = { TvLinkLog.log(it) },
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-episode-send").apply { isDaemon = true }
    },
) {
    fun sendRequest(
        session: ReceiverSessionTransport?,
        request: ContinueWatchingRequest,
        isPending: (String) -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val task = task@{
            val pending = try { isPending(request.requestId) } catch (_: Throwable) { false }
            if (!pending) {
                log("episode-send skip=stale")
                return@task
            }
            val sent = try {
                session != null && session.isLive() && session.sendContinueWatchingRequest(request)
            } catch (_: Throwable) {
                false
            }
            val stillPending = try { isPending(request.requestId) } catch (_: Throwable) { false }
            if (stillPending) {
                try { onResult(sent) } catch (_: Throwable) {}
            } else {
                log("episode-send result=stale")
            }
            if (sent) log("episode-send result=ok") else log("episode-send result=failed")
        }
        try {
            executor.execute(task)
        } catch (_: Throwable) {
            log("episode-send schedule=failed")
            try { onResult(false) } catch (_: Throwable) {}
        }
    }

    fun sendCancel(session: ReceiverSessionTransport?, cancel: ContinueWatchingCancel) {
        val task = {
            try {
                if (session != null && session.isLive()) session.sendContinueWatchingCancel(cancel)
            } catch (_: Throwable) {
                log("episode-cancel result=failed")
            }
        }
        try {
            executor.execute(task)
        } catch (_: Throwable) {
            log("episode-cancel schedule=failed")
        }
    }
}
