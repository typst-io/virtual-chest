package dev.entree.vchest.dbms

import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/** Runs database work off the main thread, and completes every future even if its work never ran. */
internal class DatabaseExecutor(private val name: String, threads: Int) {
    private val threadNumber = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        threads, threads, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "$name-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
    }

    private class Task<A>(
        val future: CompletableFuture<A>,
        val notRun: (Throwable) -> Throwable,
        val body: () -> A,
    ) : Runnable {
        override fun run() {
            try {
                future.complete(body())
            } catch (ex: Throwable) {
                future.completeExceptionally(ex)
            }
        }

        fun reject() {
            future.completeExceptionally(notRun(RejectedExecutionException("The chest repository is closed")))
        }
    }

    /** [notRun] converts the failure that is reported if [body] never started. */
    fun <A> submit(notRun: (Throwable) -> Throwable = { it }, body: () -> A): CompletableFuture<A> {
        val task = Task(CompletableFuture(), notRun, body)
        try {
            executor.execute(task)
        } catch (ex: RejectedExecutionException) {
            task.reject()
        }
        return task.future
    }

    /** Rejects new work. Work that was already accepted continues. */
    fun shutdown() {
        executor.shutdown()
    }

    /** Waits for the accepted work, then rejects what has not started without interrupting running work. */
    fun awaitOrReject(timeout: Duration) {
        try {
            executor.awaitTermination(timeout.toNanos().coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val pending = ArrayList<Runnable>()
        executor.queue.drainTo(pending)
        // Wake any idle worker and run tryTerminate() now that the queue is empty, without interrupting running work.
        executor.shutdown()
        for (task in pending) {
            (task as Task<*>).reject()
        }
    }

    /**
     * Runs [action] when no work is running anymore: before returning if that is already so, otherwise later on
     * another thread. Must be called after [shutdown].
     */
    fun whenTerminated(action: () -> Unit) {
        if (executor.isTerminated) {
            action()
            return
        }
        Thread({
            try {
                executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
                action()
            } catch (ex: Exception) {
                Logger.getLogger("VirtualChest").log(Level.WARNING, "Failed to clean up after $name", ex)
            }
        }, "$name-close").apply { isDaemon = true }.start()
    }
}
