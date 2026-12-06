package monero.internal

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import monero.common.MoneroError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Tag

@Tag("unit")
class NativeWorkerTest {

    @Test
    fun testCallReturnsTheResultOfTheTask() {
        NativeWorker("test", "The test is closed").use { worker ->
            assertEquals(42, worker.call { 42 })
        }
    }

    @Test
    fun testCallThrowsTheErrorOfTheTaskAsItIs() {
        NativeWorker("test", "The test is closed").use { worker ->
            val error = assertThrows(MoneroError::class.java) { worker.call { throw MoneroError("it failed") } }
            assertEquals("it failed", error.message)
        }
    }

    // a close that an interrupt ends half way leaves the handle of the owner freed under a queued call, so the
    // close waits the interrupt out: the owner frees the handle only after the last call has ended
    @Test
    fun testCloseWaitsAnInterruptOut() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val call = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                Thread.sleep(1000)
                finished.countDown()
            }
        }
        started.await()

        val closer = Thread {
            worker.close()
        }
        closer.start()
        Thread.sleep(100)   // the closer is in the wait by now
        closer.interrupt()
        closer.join(10000)
        assertEquals(false, closer.isAlive, "the close did not return")

        // the queued call ended, and the interrupt is still on the thread that closed
        assertEquals(true, finished.await(0, TimeUnit.MILLISECONDS))
        assertEquals(true, closer.isInterrupted)
        call.get(10, TimeUnit.SECONDS)
    }

    // the last task of a worker releases what its owner holds, and a queue entry that an interrupt of the
    // caller cancels would leak it: the final task runs whatever interrupts come
    @Test
    fun testRunFinalRunsTheTaskThroughAnInterrupt() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val ran = AtomicBoolean(false)
        val call = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                Thread.sleep(800)
            }
        }
        started.await()

        val closer = Thread {
            worker.runFinal { ran.set(true) }
        }
        closer.start()
        Thread.sleep(100)   // the closer is in the wait by now
        closer.interrupt()
        closer.join(10000)
        assertEquals(false, closer.isAlive, "the runFinal did not return")

        // the final task ran behind the call, and the interrupt is still on the thread that closed
        assertEquals(true, ran.get())
        assertEquals(true, closer.isInterrupted)
        call.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun testRunFinalThrowsTheErrorOfTheTask() {
        val worker = NativeWorker("test", "The test is closed")
        val error = assertThrows(MoneroError::class.java) { worker.runFinal { throw MoneroError("it failed") } }
        assertEquals("it failed", error.message)
    }

    // the worker runs one call at a time, so a call that waits on a call of its own worker would wait
    // on itself forever
    @Test
    fun testCallFromTheWorkerItselfFails() {
        NativeWorker("test", "The test is closed").use { worker ->
            val error = assertThrows(MoneroError::class.java) {
                worker.call { worker.call { 1 } }
            }
            assertEquals("A call of a worker can not wait on a call of the same worker", error.message)
        }
    }

    @Test
    fun testCallOfAClosedWorkerFails() {
        val worker = NativeWorker("test", "The test is closed")
        worker.close()

        val error = assertThrows(MoneroError::class.java) { worker.call { 1 } }
        assertEquals("The test is closed", error.message)
    }

    // The owner of a worker frees its handle as soon as the close returns
    @Test
    fun testCloseWaitsForTheCallThatIsRunning() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val call = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                Thread.sleep(300)
                finished.set(true)
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))

        worker.close()

        assertTrue(finished.get(), "the close returned while a call was still running")
        call.get(10, TimeUnit.SECONDS)
    }

    // a caller that an interrupt reaches while it waits for its call reads the interrupt, which is held for
    // the caller to see, and the call keeps running: the interrupt cancels the wait, not the task
    @Test
    fun testCallOfACallerThatAnInterruptReachesWhileItWaitsReadsTheInterrupt() {
        NativeWorker("test", "The test is closed").use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val error = AtomicReference<MoneroError?>()
            val held = AtomicBoolean(false)
            val caller = Thread {
                try {
                    worker.call {
                        started.countDown()
                        release.await()
                    }
                } catch (e: MoneroError) {
                    error.set(e)
                    held.set(Thread.currentThread().isInterrupted)
                }
            }
            caller.start()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            Thread.sleep(100) // the caller is waiting on its call by now
            caller.interrupt()
            caller.join(10000)
            release.countDown()

            assertEquals("Interrupted while waiting for monero-c", error.get()?.message)
            assertTrue(held.get(), "the interrupt of the caller is not held")
        }
    }

    @Test
    fun testCloseWaitsForTheCallsInTheQueue() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val queuedRan = AtomicBoolean(false)
        val running = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                Thread.sleep(300)
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val queued = CompletableFuture.runAsync { worker.call { queuedRan.set(true) } }

        // the call is queued behind the running one when the close starts
        Thread.sleep(100)
        assertFalse(queuedRan.get())
        worker.close()

        assertTrue(queuedRan.get(), "the close returned before a call that was queued ran")
        running.get(10, TimeUnit.SECONDS)
        queued.get(10, TimeUnit.SECONDS)
    }

    // a pool that lost its only thread with the final task still queued never runs the task on its own: the
    // close drains the queue and runs the plain task itself, since a queue entry that it drops releases
    // nothing its owner holds
    @Test
    fun testCloseRunsTheFinalTaskOfALostWorker() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val running = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    // the drain of the queue interrupts the call that is running
                }
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))

        // the thread of the worker dies with the final task still queued, which the worker reads from its
        // record of the thread: one that is no longer alive
        val threads = NativeWorker::class.java.getDeclaredField("thread")
        threads.isAccessible = true
        threads.set(worker, Thread("dead"))

        val ran = AtomicBoolean(false)
        worker.runFinal { ran.set(true) }

        assertTrue(ran.get(), "the final task of a lost worker was dropped")
        running.get(10, TimeUnit.SECONDS)
    }

    // a call that the drain of the queue of a lost worker cancels fails as the loss of the worker, and not
    // as the owner being closed: a close that ends cleanly runs the calls that are queued
    @Test
    fun testCallThatTheCloseOfALostWorkerDropsNamesTheLostWorker() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val running = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    // the drain of the queue interrupts the call that is running
                }
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val dead = Thread { }
        dead.start()
        dead.join(10000)
        val threads = NativeWorker::class.java.getDeclaredField("thread")
        threads.isAccessible = true
        threads.set(worker, dead)

        val dropped = CompletableFuture.runAsync { worker.call { 1 } }

        // the call is queued behind the running one when the close starts
        Thread.sleep(100)
        worker.runFinal { }

        val failure = assertThrows(ExecutionException::class.java) { dropped.get(10, TimeUnit.SECONDS) }
        val error = failure.cause as MoneroError
        assertEquals("The worker test lost its thread before the call ran", error.message)
        running.get(10, TimeUnit.SECONDS)
    }

    // a worker that never started, which a close that races the first calls of a fresh owner leaves
    // behind, drops its calls as the message of the close: the owner is closed by then
    @Test
    fun testCallThatTheCloseOfAWorkerThatNeverStartedReadsAsTheClosedMessage() {
        val worker = NativeWorker("test", "The test is closed")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val running = CompletableFuture.runAsync {
            worker.call {
                started.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    // the drain of the queue interrupts the call that is running
                }
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val threads = NativeWorker::class.java.getDeclaredField("thread")
        threads.isAccessible = true
        threads.set(worker, Thread("never started"))

        val dropped = CompletableFuture.runAsync { worker.call { 1 } }

        // the call is queued behind the running one when the close starts
        Thread.sleep(100)
        worker.runFinal { }

        val failure = assertThrows(ExecutionException::class.java) { dropped.get(10, TimeUnit.SECONDS) }
        val error = failure.cause as MoneroError
        assertEquals("The test is closed", error.message)
        running.get(10, TimeUnit.SECONDS)
    }
}
