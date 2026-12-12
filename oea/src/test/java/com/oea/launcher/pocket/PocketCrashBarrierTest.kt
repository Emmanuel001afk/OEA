package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Containment is the hard requirement: a pocket fault is logged with the
 * part that failed, closes only its own window, and never reaches the
 * launcher. These tests hold the parts CI can prove — the report's identity
 * (record, stage, component), the swallow at every boundary, and the state
 * machine a window's life runs on. The on-device crash drill (forced throw,
 * one window closes, launcher survives) is slice 6's matrix; this is the
 * contract it will exercise.
 */
class PocketCrashBarrierTest {

    private fun boom(): RuntimeException = throw IllegalStateException("bad pocket")

    // ------------------------------------------------------------------ contain

    @Test
    fun aSuccessfulBlockReportsNothing() {
        val sunk = ArrayList<CrashReport>()
        val report = PocketCrashBarrier.contain("r1", Stage.LOAD, { r, _ -> sunk.add(r) }) {
            // nothing throws
        }
        assertNull(report)
        assertTrue(sunk.isEmpty())
    }

    @Test
    fun aThrowBecomesAReportNamingRecordStageAndComponent() {
        val sunk = ArrayList<Pair<CrashReport, Throwable>>()
        val report = PocketCrashBarrier.contain("r42", Stage.ATTACH, { r, e -> sunk.add(r to e) }) {
            boom()
        }
        assertNotNull(report)
        assertEquals("r42", report!!.recordId)
        assertEquals(Stage.ATTACH, report.stage)
        assertEquals(IllegalStateException::class.java.name, report.errorClass)
        assertEquals("bad pocket", report.message)
        // The component answers "what crashed where": the stage plus the top
        // frame — the frame is the test method that threw.
        assertTrue("component should carry the stage: ${report.component}", report.component.contains("attach"))
        assertTrue("component should carry the top frame: ${report.component}", report.component.contains("boom"))
        assertTrue(report.frames.isNotEmpty())
        // The sink receives the report AND the original throwable — the fault
        // shield records the real error, not a rewrapped stand-in.
        assertEquals(1, sunk.size)
        assertEquals(report, sunk[0].first)
        assertEquals(IllegalStateException::class.java.name, sunk[0].second.javaClass.name)
    }

    @Test
    fun aSinkThatItselfThrowsCannotBecomeASecondCrash() {
        val report = PocketCrashBarrier.contain("r7", Stage.MOUNT, { _, _ ->
            throw RuntimeException("the logger is broken too")
        }) {
            boom()
        }
        // The original fault still comes back — reporting is best-effort.
        assertNotNull(report)
        assertEquals(Stage.MOUNT, report!!.stage)
    }

    @Test
    fun publishingAReportNeverThrows() {
        // The default sink runs Log + the fault shield; in any environment
        // where either misbehaves, publish must still return normally —
        // logging a crash is not allowed to be a second crash.
        val report = CrashReport.of("r9", Stage.THREAD, RuntimeException("x"), threadName = "pocket-test")
        PocketCrashBarrier.publish(report, RuntimeException("x"))
    }

    // ----------------------------------------------------------- thread handler

    @Test
    fun aPocketThreadCrashIsReportedClosedAndSwallowed() {
        val sunk = ArrayList<CrashReport>()
        val closed = ArrayList<CrashReport>()
        val handler = PocketCrashBarrier.threadHandler("r5", { r, _ -> sunk.add(r) }) { r ->
            closed.add(r)
        }
        val thread = Thread { }
        handler.uncaughtException(thread, RuntimeException("thread died"))

        assertEquals(1, sunk.size)
        assertEquals(1, closed.size)
        val report = sunk[0]
        assertEquals("r5", report.recordId)
        assertEquals(Stage.THREAD, report.stage)
        assertTrue("component should name the thread: ${report.component}", report.component.contains("thread"))
        // The handler has no path to a default handler — nothing here can end
        // the process; that absence IS the containment.
        assertEquals(report, closed[0])
    }

    // --------------------------------------------------------------- state machine

    @Test
    fun aSessionWalksBeginReadyCloseExactlyOnce() {
        val state = PocketSessionState()
        assertEquals(PocketSessionState.State.IDLE, state.state)
        assertTrue(state.begin())
        assertEquals(PocketSessionState.State.STARTING, state.state)
        assertTrue(state.isActive)
        // Beginning twice is refused — one session, one life.
        assertFalse(state.begin())
        assertTrue(state.ready())
        assertEquals(PocketSessionState.State.RUNNING, state.state)
        assertTrue(state.close())
        assertEquals(PocketSessionState.State.CLOSED, state.state)
        assertFalse(state.isActive)
        // Closing twice is idempotent, and a closed session cannot be revived.
        assertTrue(state.close())
        assertFalse(state.ready())
        assertFalse(state.fail())
    }

    @Test
    fun aFailedSessionIsStillCloseableAndStaysFailedUntilClosed() {
        val state = PocketSessionState()
        state.begin()
        assertTrue(state.fail())
        assertEquals(PocketSessionState.State.FAILED, state.state)
        // Failing twice is still failed, not an error.
        assertTrue(state.fail())
        assertFalse(state.ready())
        assertTrue(state.close())
        assertEquals(PocketSessionState.State.CLOSED, state.state)
    }

    @Test
    fun readyIsIllegalBeforeBeginAndFailIsIllegalWhenIdle() {
        val state = PocketSessionState()
        assertFalse(state.ready())
        assertFalse(state.fail())
        assertEquals(PocketSessionState.State.IDLE, state.state)
    }

    // ------------------------------------------------------------------- watchdog

    @Test
    fun theWatchdogOnlyCallsAHungOpenAFailure() {
        // Still STARTING at the deadline = opening hung.
        assertTrue(watchdogShouldFail(PocketSessionState.State.STARTING))
        // Anything that already settled is nobody's fault anymore.
        assertFalse(watchdogShouldFail(PocketSessionState.State.RUNNING))
        assertFalse(watchdogShouldFail(PocketSessionState.State.FAILED))
        assertFalse(watchdogShouldFail(PocketSessionState.State.CLOSED))
        assertFalse(watchdogShouldFail(PocketSessionState.State.IDLE))
    }
}
