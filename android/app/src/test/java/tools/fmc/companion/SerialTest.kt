package tools.fmc.companion

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SerialTest {
    /** Overlapping checks share one read; once it finishes, the next check reads again. */
    @Test fun overlappingRunsShareOneRun() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flight = SingleFlight(scope)
            var runs = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = flight.run {
                runs++
                started.complete(Unit)
                release.await()
            }
            started.await()
            val second = flight.run { runs++ }
            assertSame(first, second)
            assertEquals(1, runs)

            release.complete(Unit)
            first.join()

            val next = flight.run { runs++ }
            assertNotSame(first, next)
            next.join()
            assertEquals(2, runs)
        } finally {
            scope.cancel()
        }
    }

    /** A cancelled run clears the flight: the next caller starts a fresh one. */
    @Test fun cancelledRunClearsTheFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flight = SingleFlight(scope)
            var runs = 0
            val started = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val cancelled = flight.run {
                runs++
                started.complete(Unit)
                hold.await()
            }
            started.await()
            cancelled.cancel()
            cancelled.join()
            assertTrue(cancelled.isCancelled)

            val next = flight.run { runs++ }
            assertNotSame(cancelled, next)
            next.join()
            assertEquals(2, runs)
        } finally {
            scope.cancel()
        }
    }

    /** A cancelled waiter doesn't cancel the shared run; later callers still join it. */
    @Test fun cancelledWaiterLeavesTheRunAlone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flight = SingleFlight(scope)
            var runs = 0
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val run = flight.run {
                runs++
                started.complete(Unit)
                release.await()
            }
            started.await()
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                flight.run { runs++ }.join()
            }
            waiter.cancel()
            waiter.join()
            assertTrue(run.isActive)
            release.complete(Unit)
            run.join()
            assertEquals(1, runs)
        } finally {
            scope.cancel()
        }
    }

    /** The busy gate takes one caller at a time and reopens after exit. */
    @Test fun busyGateTakesOneAtATime() {
        val gate = BusyGate()
        assertFalse(gate.isHeld)
        assertTrue(gate.enter())
        assertTrue(gate.isHeld)
        assertFalse(gate.enter())
        gate.exit()
        assertFalse(gate.isHeld)
        assertTrue(gate.enter())
        gate.exit()
    }

    /** Racing callers still let only one through. */
    @Test fun busyGateAdmitsOneRacer() {
        val gate = BusyGate()
        val entered = AtomicInteger()
        val start = CountDownLatch(1)
        val threads = List(8) {
            Thread {
                start.await()
                if (gate.enter()) entered.incrementAndGet()
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(1, entered.get())
        assertTrue(gate.isHeld)
        gate.exit()
    }
}
