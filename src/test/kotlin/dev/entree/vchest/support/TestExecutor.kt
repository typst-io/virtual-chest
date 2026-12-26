package dev.entree.vchest.support

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Runs work on the test thread, the only one on which Mockito's static and construction mocks apply.
 *
 * If [deferred], accepted work waits for [runNext], or for [awaitTermination] like in a real executor.
 */
class TestExecutor(private val deferred: Boolean = false) : AbstractExecutorService() {
    private val tasks = ArrayDeque<Runnable>()
    private var stopped = false

    val pending: Int get() = tasks.size

    override fun execute(command: Runnable) {
        if (stopped) throw RejectedExecutionException("The test executor is stopped")
        if (deferred) tasks.addLast(command) else command.run()
    }

    fun runNext() = tasks.removeFirst().run()

    fun runAll() {
        while (tasks.isNotEmpty()) runNext()
    }

    override fun shutdown() {
        stopped = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        stopped = true
        return tasks.toMutableList().also { tasks.clear() }
    }

    override fun isShutdown(): Boolean = stopped

    override fun isTerminated(): Boolean = stopped && tasks.isEmpty()

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
        runAll()
        return isTerminated
    }
}
