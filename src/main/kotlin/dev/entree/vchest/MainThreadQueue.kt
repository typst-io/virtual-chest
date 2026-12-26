package dev.entree.vchest

import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Work for the main thread. Unlike scheduler tasks, it can still run while the plugin is being disabled.
 *
 * Any thread may call [execute]; the other functions belong to the main thread.
 */
class MainThreadQueue(private val logger: () -> Logger) : Executor {
    private val tasks = LinkedBlockingQueue<Runnable>()
    private val lock = Any()
    private var closed = false

    override fun execute(command: Runnable) {
        synchronized(lock) {
            if (closed) throw RejectedExecutionException("The plugin is disabled")
            tasks.add(command)
        }
    }

    /** Runs the work queued so far. Work added meanwhile waits for the next call, so this always returns. */
    fun drain() {
        repeat(tasks.size) {
            runSafely(tasks.poll() ?: return)
        }
    }

    /** Waits up to [maxWait] for work and runs it as soon as it arrives. Returns once some work has run. */
    fun drainFor(maxWait: Duration) {
        val deadline = System.nanoTime() + maxWait.toNanos()
        var interrupted = false
        try {
            while (true) {
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
                val task = try {
                    tasks.poll(remaining, TimeUnit.NANOSECONDS)
                } catch (ex: InterruptedException) {
                    interrupted = true
                    continue
                }
                if (task != null) {
                    runSafely(task)
                    drain()
                }
                return
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Rejects new work, then runs what was already accepted. */
    fun close() {
        synchronized(lock) { closed = true }
        drain()
    }

    private fun runSafely(task: Runnable) {
        try {
            task.run()
        } catch (ex: Throwable) {
            logger().log(Level.SEVERE, "Error while running a task on the main thread", ex)
        }
    }
}
