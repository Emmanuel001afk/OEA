package com.oea.launcher.pocket

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class PocketMainThreadCallTest {
    @Test fun runsOnDispatchedThread() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "guest-main") }
        try {
            val name = pocketMainThreadCall(false, { executor.execute(it); true }, 1000) {
                Thread.currentThread().name
            }
            assertEquals("guest-main", name)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun mainThreadDoesNotPost() {
        assertEquals(7, pocketMainThreadCall(true, { fail("must not post"); false }, 1000) { 7 })
    }

    @Test fun timedOutQueuedTaskDoesNotRunLater() {
        var queued: Runnable? = null
        val ran = AtomicBoolean(false)
        try {
            pocketMainThreadCall(false, { queued = it; true }, 10) { ran.set(true) }
            fail("expected timeout")
        } catch (_: TimeoutException) { }
        queued!!.run()
        assertFalse(ran.get())
    }

    @Test fun propagatesOriginalFailure() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val expected = IllegalStateException("factory failed")
            try {
                pocketMainThreadCall(false, { executor.execute(it); true }, 1000) { throw expected }
                fail("expected failure")
            } catch (actual: IllegalStateException) {
                assertSame(expected, actual)
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(1, TimeUnit.SECONDS)
        }
    }
}
