package com.lagradost.cloudstream3.tvlink.progress

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * A lane driven by the test: tasks queue up and only run when the test drains them, always on a worker
 * thread (never the test/"main" thread), so fakes can prove sync never touches stores or sockets there.
 */
internal class ManualExec(name: String = "manual-lane") : ProgressExec {
    @Volatile private var workerThread: Thread? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, name).also { it.isDaemon = true; workerThread = it } }
    private val ready = ConcurrentLinkedQueue<() -> Unit>()

    private class Timer(val dueAt: Long, val task: () -> Unit, @Volatile var cancelled: Boolean = false)
    private val timers = ArrayList<Timer>()
    @Volatile private var virtualNow = 0L

    override fun execute(task: () -> Unit) { ready.add(task) }

    override fun schedule(delayMs: Long, task: () -> Unit): ProgressTimer {
        val timer = Timer(virtualNow + delayMs, task)
        synchronized(timers) { timers += timer }
        return ProgressTimer { timer.cancelled = true }
    }

    override fun onLane(): Boolean = Thread.currentThread() === workerThread

    override fun <T> call(block: () -> T): T {
        if (onLane()) return block()
        return worker.submit<T> { runReady(); block() }.get()
    }

    private fun runReady(): Boolean {
        var ran = false
        while (true) {
            val task = ready.poll() ?: break
            try { task() } catch (error: Throwable) { failures += error }
            ran = true
        }
        return ran
    }

    val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()

    /** Runs queued tasks; with [advanceMs] first moves virtual time and runs the timers that became due. */
    fun drain(advanceMs: Long = 0L): Boolean = worker.submit<Boolean> {
        var ran = runReady()
        virtualNow += advanceMs
        while (true) {
            val due = synchronized(timers) {
                val t = timers.filter { !it.cancelled && it.dueAt <= virtualNow }.minByOrNull { it.dueAt }
                if (t != null) timers.remove(t)
                t
            } ?: break
            try { due.task() } catch (error: Throwable) { failures += error }
            ran = true
            ran = runReady() || ran
        }
        ran
    }.get()

    fun pendingTimers(): Int = synchronized(timers) { timers.count { !it.cancelled } }

    fun shutdown() { worker.shutdownNow() }
}
