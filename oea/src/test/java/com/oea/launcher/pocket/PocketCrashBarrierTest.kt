package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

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

    @Test
    fun hostOutcomeGateSuppressesStartupThreadDuplicatesAndLateCallbacksAfterCancel() {
        val startupCrash = PocketOutcomeGate()
        // A worker fails during Application.onCreate; startup completion and the
        // queued worker report race to tell the host. Only one may win.
        assertTrue(startupCrash.claimFailure())
        assertFalse(startupCrash.claimFailure())
        assertFalse(startupCrash.claimReady())

        val running = PocketOutcomeGate()
        assertTrue(running.claimReady())
        assertFalse(running.claimReady())
        assertTrue(running.claimFailure())
        assertFalse(running.claimFailure())

        val cancelled = PocketOutcomeGate()
        cancelled.cancel()
        assertFalse(cancelled.claimReady())
        assertFalse(cancelled.claimFailure())
    }

    @Test
    fun watchdogTransitionAndReadyHaveExactlyOneWinner() {
        repeat(200) {
            val state = PocketSessionState()
            assertTrue(state.begin())
            val readyWon = AtomicBoolean(false)
            val timeoutWon = AtomicBoolean(false)
            val start = CountDownLatch(1)
            val readyThread = Thread {
                start.await()
                if (state.ready()) readyWon.set(true)
            }
            val timeoutThread = Thread {
                start.await()
                if (state.failStarting()) timeoutWon.set(true)
            }
            readyThread.start(); timeoutThread.start()
            start.countDown()
            readyThread.join(2_000); timeoutThread.join(2_000)
            assertFalse(readyThread.isAlive || timeoutThread.isAlive)
            assertTrue(readyWon.get() xor timeoutWon.get())
            if (readyWon.get()) {
                assertEquals(PocketSessionState.State.RUNNING, state.state)
                assertFalse(state.failStarting())
            } else {
                assertEquals(PocketSessionState.State.FAILED, state.state)
                assertFalse(state.ready())
            }
        }
    }

    @Test
    fun aClosedSessionCannotPublishAWatchdogTransition() {
        val state = PocketSessionState()
        state.begin()
        state.close()
        assertFalse(state.failStarting())
        assertEquals(PocketSessionState.State.CLOSED, state.state)
    }

    @Test
    fun guestLoaderOwnershipClosesEveryWindowSharingThatApplicationOnlyOncePerWindow() {
        val loader = object : ClassLoader(null) {}
        val calls = ArrayList<String>()
        val first = PocketCrashBarrier.registerSession(loader, "r1") { report, _ -> calls += report.recordId }
        val second = PocketCrashBarrier.registerSession(loader, "r1") { report, _ -> calls += report.recordId }
        val otherLoader = object : ClassLoader(null) {}
        val third = PocketCrashBarrier.registerSession(otherLoader, "r2") { report, _ -> calls += report.recordId }
        try {
            val guest = Thread { }.apply {
                name = "DefaultDispatcher-worker-5"
                contextClassLoader = loader
            }
            val root = IllegalStateException("BiliBili database initialisation failed")
            val wrapper = RuntimeException("Fatal exception in coroutines machinery. " + "x".repeat(500), root)
            assertTrue(PocketCrashBarrier.handleUncaught(guest, wrapper))
            assertEquals(listOf("r1", "r1"), calls)
            first()
            calls.clear()
            assertTrue(PocketCrashBarrier.handleUncaught(guest, root))
            assertEquals(listOf("r1"), calls)
            val message = pocketFaultMessage(wrapper)
            assertTrue(message, message.startsWith("caused by java.lang.IllegalStateException: BiliBili"))
            val report = CrashReport.of("r1", Stage.THREAD, wrapper, guest.name)
            assertTrue(report.frames.any { it.startsWith("Caused by: java.lang.IllegalStateException") })
        } finally {
            first(); second(); third()
            PocketCrashBarrier.unregisterSession(loader)
            PocketCrashBarrier.unregisterSession(otherLoader)
        }
        val ordinary = Thread { }.apply { contextClassLoader = loader }
        assertFalse(PocketCrashBarrier.handleUncaught(ordinary, RuntimeException("late")))
    }

    @Test
    fun longPlaySplitPathsKeepNativeLibraryAndLinkerCauseInsideHeadline() {
        val path = "/data/app/~~QPsLXA1kV8RPH3zmuK8LeA==/" +
            "com.gtbank.gtworldv1-qfotOFrF8E4B1lJ-PcnoAw==/" +
            "split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so"
        val root = UnsatisfiedLinkError(
            "Shared library \"$path\" already opened by the original app; cannot open it again"
        )
        val message = pocketFaultMessage(NoClassDefFoundError("pairip init").initCause(root))
        val headline = message.take(220)
        assertTrue(headline, headline.contains("…/com.gtbank.gtworldv1/split_config.arm64_v8a.apk"))
        assertTrue(headline, headline.contains("lib/arm64-v8a/libpairipcore.so"))
        assertTrue(headline, headline.contains("already opened by the original app"))
        assertFalse(headline.contains("~~QPsLXA1"))
    }

    @Test
    fun adoptedStorageLauncherPathsAreCompactedWithoutLosingClassOrApk() {
        val raw = "Didn't find class \"com.ebay.mobile.home.impl.main.MainActivity\" on path: " +
            "DexPathList[[zip file \"/mnt/expand/91ad398b-d0a6-41ad-8555-3c806e077047/" +
            "app/~~Z3Vzf20vGna/com.ebay.mobile-abcdefghijklm==/base.apk\"]]"
        val compact = compactPocketInstallPaths(raw)
        assertTrue(compact.contains("com.ebay.mobile.home.impl.main.MainActivity"))
        assertTrue(compact.contains("…/com.ebay.mobile/base.apk"))
        assertFalse(compact.contains("91ad398b-d0a6"))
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
