package com.lagradost.cloudstream3.tvlink.player

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** One daemon poster-fetch executor shared by every player port in this process. */
internal object PlayerArtworkExecutor {
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-poster").apply { isDaemon = true }
    }
}
