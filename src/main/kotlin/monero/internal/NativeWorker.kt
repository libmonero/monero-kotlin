package monero.internal

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import monero.common.MoneroError

/**
 * One thread for the calls of a daemon or a wallet, which run one after the other. A call that reaches the worker after
 * its close fails with the message of the owner, since a wallet and a daemon say that they are closed in their own words.
 *
 * The stack is 8 MB, as the main thread of Linux: the default of a thread of the JVM is 1 MB, and monero-cpp parses
 * JSON by recursion.
 */
internal class NativeWorker(private val name: String, private val closedMessage: String) : AutoCloseable {

    @Volatile private var thread: Thread? = null

    // whether the thread of the worker was alive when its close began, which a call that the close then
    // dropped from the queue reads: a close that began on a live thread is one that ended its calls, while
    // a close that found the thread already dead is a loss that the caller can tell from the close's message
    @Volatile private var closedOnLiveThread = false

    // the pool is taken raw, since the close needs its queue: the wrapper of newSingleThreadExecutor hides it
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { task ->
        Thread(null, task, name, STACK_SIZE).apply {
            isDaemon = true
            thread = this
        }
    }

    /**
     * Run a call on the thread of the worker, and wait for its result. An error of the call is thrown as it is.
     */
    fun <T> call(task: () -> T): T {

        // the worker runs one call at a time: a call that waits on a call of its own worker waits
        // on itself, which never ends
        if (Thread.currentThread() === thread) {
            throw MoneroError("A call of a worker can not wait on a call of the same worker")
        }
        val future = try {
            executor.submit(Callable { task() })
        } catch (e: RejectedExecutionException) {
            throw MoneroError(closedMessage, e)
        }
        try {
            return future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: CancellationException) {
            // a call whose task the close dropped from the queue. A worker that never started, which a close
            // that races the first calls of a fresh owner leaves behind, and a close that began on a live
            // thread, which ended its calls and dropped the ones that queued behind its shutdown, are the
            // owner closing under the call, and only a close that found the thread of a started worker
            // already dead is a loss that the caller can tell from the message of the close
            val worker = thread
            val started = worker != null && worker.state != Thread.State.NEW
            val lost = started && !closedOnLiveThread
            throw MoneroError(if (lost) "The worker $name lost its thread before the call ran" else closedMessage, e)
        } catch (e: InterruptedException) {
            future.cancel(false)
            Thread.currentThread().interrupt()
            throw MoneroError("Interrupted while waiting for monero-c", e)
        }
    }

    /**
     * Run the last task of the worker and stop the thread after it, waiting for it whatever interrupts come: the
     * task releases what its owner holds, and a queue entry that an interrupt of the caller cancels would leak it.
     * The task runs on the thread of the worker, or on the thread that calls this when the worker lost its thread
     * with the task still queued, and a task that neither ran nor failed was dropped from the queue, which is an
     * error: what it releases stays where it is.
     */
    fun runFinal(task: () -> Unit) {
        val failure = arrayOfNulls<Throwable>(1)
        val ran = AtomicBoolean(false)
        executor.execute {
            try {
                task()
            } catch (t: Throwable) {
                failure[0] = t
            } finally {
                ran.set(true)
            }
        }
        close()
        if (!ran.get()) throw MoneroError("The final task of the worker $name was dropped from its queue, and what it releases is not released")
        val error = failure[0]
        if (error != null) throw error
    }

    /**
     * Stop the thread after the calls that are in the queue, and wait until it has run them: the owner frees its handle
     * right after the close, and a call that is still queued would run on a freed handle. The wait is not
     * interruptible, since a close that ends half way leaves the handle freed under a call that is still queued: an
     * interrupt of the closing thread is held and restored when the calls have ended.
     */
    override fun close() {
        closedOnLiveThread = thread?.isAlive == true
        executor.shutdown()
        var interrupted = false
        while (!executor.isTerminated) {
            // a pool that has no thread with tasks still queued never terminates on its own, and the calls
            // that wait on the queued tasks wait with it: the queue is drained when that happens, which a
            // shutdown that races the start of the worker reaches as well as a thread that died
            val worker = thread
            if (worker != null && !worker.isAlive && !executor.queue.isEmpty()) {
                // a call that the drain cancels reads as the loss of the worker, and a plain task, which the
                // final task of runFinal is, runs on the thread that closes: a queue entry that the drain
                // drops releases nothing its owner holds
                for (task in executor.shutdownNow()) {
                    if (task is Future<*>) task.cancel(false) else task.run()
                }
            } else {
                try {
                    // bounded, so the state above is looked for while the last calls end
                    executor.awaitTermination(50, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    companion object {
        private const val STACK_SIZE = 8L * 1024 * 1024
    }
}
