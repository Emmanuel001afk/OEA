package com.oea.launcher.pocket

import android.content.res.Configuration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketGuestPolicyTest {
    @Test
    fun publicEmbeddedSurfaceApiIsRequired() {
        assertFalse(supportsIsolatedPocketSurface(26))
        assertFalse(supportsIsolatedPocketSurface(29))
        assertFalse(supportsIsolatedPocketSurface(30))
        assertFalse(supportsIsolatedPocketSurface(31))
        assertFalse(supportsIsolatedPocketSurface(32))
        assertTrue(supportsIsolatedPocketSurface(33))
        assertTrue(supportsIsolatedPocketSurface(36))
    }

    @Test
    fun guestSlotNamesAreExactAndBounded() {
        repeat(PocketGuestSlots.COUNT) { slot ->
            assertEquals("com.oea.launcher.pocket.PocketGuestService$slot", PocketGuestSlots.componentClass(slot))
            assertEquals("pocket$slot", PocketGuestSlots.processSuffix(slot))
            assertEquals("com.oea.launcher:pocket$slot", PocketGuestSlots.processName("com.oea.launcher", slot))
            assertEquals(slot, PocketGuestSlots.slotForProcess("com.oea.launcher:pocket$slot"))
        }
        assertNull(PocketGuestSlots.slotForProcess("com.oea.launcher"))
        assertNull(PocketGuestSlots.slotForProcess("com.oea.launcher:clone"))
        assertNull(PocketGuestSlots.slotForProcess("com.oea.launcher:pocket01"))
        assertNull(PocketGuestSlots.slotForProcess("com.oea.launcher:pocket6"))
        assertNull(PocketGuestSlots.slotForProcess("com.oea.launcher:pocket0_helper"))
        assertNull(PocketGuestSlots.slotForProcess(null))
    }

    @Test
    fun differentAppsNeverShareAProcessButLiveHandoffOfOneAppCan() {
        val allocator = PocketGuestSlotAllocator(slotCount = 3)
        val whatsappFloat = allocator.acquire("s1", "whatsapp", 0)!!
        val galleryFloat = allocator.acquire("s2", "gallery", 0)!!
        val whatsappFull = allocator.acquire("s3", "whatsapp", 0)!!
        assertEquals(0, whatsappFloat.slot)
        assertEquals(1, galleryFloat.slot)
        assertEquals(0, whatsappFull.slot)
        assertEquals(whatsappFloat, allocator.acquire("s1", "whatsapp", 10))
        assertTrue(allocator.acquire("s4", "third", 10)!!.slot != whatsappFloat.slot)
    }

    @Test
    fun releasedSlotIsQuarantinedUntilOldNativeLoaderCanBeGone() {
        val allocator = PocketGuestSlotAllocator(slotCount = 2, quarantineMs = 1_500)
        val old = allocator.acquire("old", "whatsapp", 100)!!
        assertEquals(0, old.slot)
        assertEquals(old, allocator.release("old", 200))
        val retry = allocator.acquire("retry", "whatsapp", 300)!!
        assertEquals(1, retry.slot)
        assertNull(allocator.acquire("at-capacity", "gallery", 301))
        allocator.release("retry", 350)
        assertNull(allocator.acquire("too-early", "gallery", 1_699))
        val fresh = allocator.acquire("fresh", "whatsapp", 1_701)
        assertEquals(0, fresh?.slot)
    }

    @Test
    fun closingOneOfTwoHostsDoesNotKillTheirSharedLiveAppProcess() {
        val allocator = PocketGuestSlotAllocator(slotCount = 3)
        allocator.acquire("float", "whatsapp", 0)!!
        allocator.acquire("full", "whatsapp", 0)!!
        allocator.release("float", 10)
        val gallery = allocator.acquire("gallery", "gallery", 11)
        // Slot 0 was still live for `full`, so Gallery takes slot 1 immediately;
        // slot 0 was NOT quarantined/killed under the surviving full-screen host.
        assertEquals(1, gallery?.slot)
        assertEquals(listOf("full"), allocator.leasesForRecord("whatsapp").map { it.sessionId })
        assertFalse(shouldRetirePocketSlot(forceEvenIfShared = false, slotStillLeased = true))
        assertTrue(shouldRetirePocketSlot(forceEvenIfShared = false, slotStillLeased = false))
        assertTrue(shouldRetirePocketSlot(forceEvenIfShared = true, slotStillLeased = true))
        allocator.quarantine(0, 20)
        val afterForcedFailure = allocator.acquire("replacement", "whatsapp", 30)!!
        assertEquals(2, afterForcedFailure.slot)
    }

    @Test
    fun capacityFailsClosedAndSessionCannotChangeRecords() {
        val allocator = PocketGuestSlotAllocator(slotCount = 1)
        allocator.acquire("one", "a", 0)!!
        assertNull(allocator.acquire("two", "b", 0))
        assertTrue(runCatching { allocator.acquire("one", "b", 0) }.isFailure)
    }

    @Test
    fun forceKillRequiresLiveBinderAndMatchingNonRecycledProcess() {
        val expected = "com.oea.launcher:pocket2"
        assertTrue(shouldForceKillPocketProcess(42, true, expected, expected + "\u0000"))
        assertTrue(shouldForceKillPocketProcess(42, true, expected, null))
        assertFalse(shouldForceKillPocketProcess(42, true, expected, ""))
        assertFalse(shouldForceKillPocketProcess(42, true, expected, "<defunct>"))
        assertFalse(shouldForceKillPocketProcess(42, true, expected, "com.oea.launcher"))
        assertFalse(shouldForceKillPocketProcess(42, true, expected, "com.oea.launcher:pocket3"))
        assertFalse(shouldForceKillPocketProcess(42, false, expected, expected))
        assertFalse(shouldForceKillPocketProcess(0, true, expected, expected))
    }

    @Test
    fun staleRetirementCannotKillAReboundGuestAndEachTokenWinsOnce() {
        val retirement = PocketGuestRetirement()
        val stale = retirement.retirementToken()!!
        retirement.onClientConnected()
        var kills = 0
        assertFalse(retirement.retireIfCurrent(stale) { kills++ })
        assertEquals(0, kills)
        assertTrue(retirement.hasClient())
        assertNull(retirement.retirementToken())

        retirement.onClientDisconnected()
        val current = retirement.retirementToken()!!
        assertTrue(retirement.retireIfCurrent(current) { kills++ })
        assertFalse(retirement.retireIfCurrent(current) { kills++ })
        assertEquals(1, kills)
    }

    @Test
    fun exitEvidenceMatchesExactPidSlotAndDisconnectWindow() {
        val process = "com.oea.launcher:pocket0"
        fun exit(pid: Int = 426, name: String = process, at: Long = 10_050L) = PocketGuestExitEvidence(
            pid = pid,
            processName = name,
            kind = PocketGuestExitKind.CRASH_NATIVE,
            rawReason = 5,
            status = 11,
            description = "native abort",
            importance = 100,
            pssKb = 120_000,
            rssKb = 180_000,
            timestampMs = at
        )
        val candidates = listOf(
            exit(at = 1_000L),
            exit(pid = 427, at = 10_060L),
            exit(name = "com.oea.launcher:pocket1", at = 10_070L),
            exit(at = 10_040L),
            exit(at = 10_050L)
        )
        assertEquals(10_050L, selectPocketGuestExitEvidence(candidates, 426, process, 10_000L)?.timestampMs)
        assertNull(selectPocketGuestExitEvidence(candidates, 999, process, 10_000L))
        // Same PID and slot, but this record predates the current Attempt: a
        // rapidly recycled PID must not turn its previous death into ours.
        val recycled = listOf(exit(at = 5_000L))
        assertNull(selectPocketGuestExitEvidence(recycled, 426, process, 10_000L, processStartedAtMs = 6_000L))
        assertEquals(5_000L, selectPocketGuestExitEvidence(recycled, 426, process, 10_000L)?.timestampMs)
    }

    @Test
    fun exitMessagesSayOnlyWhatAndroidRecorded() {
        fun evidence(kind: PocketGuestExitKind, reason: Int, status: Int) = PocketGuestExitEvidence(
            pid = 426,
            processName = "com.oea.launcher:pocket0",
            kind = kind,
            rawReason = reason,
            status = status,
            description = "binder died\n details",
            importance = 100,
            pssKb = 1_000,
            rssKb = 2_000,
            timestampMs = 10_000L
        )
        val native = pocketGuestExitMessage(evidence(PocketGuestExitKind.CRASH_NATIVE, 5, 11))
        assertTrue(native.contains("confirmed a native crash"))
        assertTrue(native.contains("SIGSEGV"))
        val killed = pocketGuestExitMessage(evidence(PocketGuestExitKind.SIGNALED, 2, 9))
        assertTrue(killed.contains("SIGKILL"))
        assertTrue(killed.contains("memory pressure"))
        assertFalse(killed.contains("confirmed a native crash"))
        val self = pocketGuestExitMessage(evidence(PocketGuestExitKind.EXIT_SELF, 1, 0))
        assertTrue(self.contains("retirement/lifecycle"))
        val detail = pocketGuestExitDetail(evidence(PocketGuestExitKind.LOW_MEMORY, 3, 9))
        assertTrue(detail.contains("androidExit=LOW_MEMORY(3)"))
        assertTrue(detail.contains("system=\"binder died details\""))
        val killedByPid = pocketGuestExitMessage(
            evidence(PocketGuestExitKind.OTHER, 13, 0).copy(subReason = 12),
            "after-first-frame"
        )
        assertTrue(killedByPid, killedByPid.startsWith("[OTHER status=0 subreason=KILL_PID phase=after-first-frame]"))
        assertTrue(killedByPid.contains("Android ended the guest process (KILL_PID)"))
        assertTrue(pocketGuestExitDetail(evidence(PocketGuestExitKind.OTHER, 13, 0).copy(subReason = 6))
            .contains("subReason=MEMORY_PRESSURE(6)"))
        val aospSummary = "ApplicationExitInfo(timestamp=now pid=426 reason=13 (OTHER) " +
            "subreason=12 (KILL PID) status=0)"
        assertEquals(12, pocketExitSubReasonFromSummary(aospSummary))
        assertEquals(0, pocketExitSubReasonFromSummary("OEM exit record without a subtype"))
    }

    @Test
    fun startupPhaseAcceptsOnlyBoundedProtocolStages() {
        val webview = pocketGuestStartupOrdinal("WEBVIEW")
        val window = pocketGuestStartupOrdinal("WINDOW_CONTEXT")
        val surface = pocketGuestStartupOrdinal("SURFACE_HOST")
        val attach = pocketGuestStartupOrdinal("ATTACH")
        val load = pocketGuestStartupOrdinal("LOAD")
        val application = pocketGuestStartupOrdinal("APPLICATION")
        val createView = pocketGuestStartupOrdinal("CREATE_VIEW")
        val mount = pocketGuestStartupOrdinal("MOUNT")
        val viewAttach = pocketGuestStartupOrdinal("VIEW_ATTACH")
        val transfer = pocketGuestStartupOrdinal("SURFACE_TRANSFER")
        assertEquals("webview", pocketGuestStartupPhase(webview))
        assertEquals("window-context", pocketGuestStartupPhase(window))
        assertEquals("surface-host", pocketGuestStartupPhase(surface))
        assertEquals("create-view", pocketGuestStartupPhase(createView))
        assertEquals("view-attach", pocketGuestStartupPhase(viewAttach))
        assertEquals("surface-transfer", pocketGuestStartupPhase(transfer))
        assertTrue(webview < window && window < surface && surface < attach)
        assertTrue(attach < load && load < application && application < createView)
        assertTrue(createView < mount && mount < viewAttach && viewAttach < transfer)
        assertEquals(-1, pocketGuestStartupOrdinal("MAIN"))
        assertEquals(-1, pocketGuestStartupOrdinal(null))
        assertEquals(-1, pocketGuestStartupOrdinal("A".repeat(41)))
        assertEquals("startup-after-bind", pocketGuestStartupPhase(-1))
    }

    @Test
    fun resetWaitsForConfirmedReapingNotMerelyAKillRequest() {
        val process = "com.oea.launcher:pocket0"
        assertTrue(isPocketGuestReaped(0, false, process, null))
        assertFalse(isPocketGuestReaped(44, true, process, ""))
        assertFalse(isPocketGuestReaped(44, false, process, process + "\u0000"))
        assertFalse(isPocketGuestReaped(44, false, process, null))
        assertTrue(isPocketGuestReaped(44, false, process, ""))
        assertTrue(isPocketGuestReaped(44, false, process, "com.oea.launcher:pocket1\u0000"))
    }

    @Test
    fun webViewStorageSuffixIsDeterministicAndDirectorySafe() {
        val normal = pocketWebViewSuffix("pmxl6tnxe_690")
        assertEquals("oea_pocket_pmxl6tnxe_690", normal)
        val hostile = pocketWebViewSuffix("../../..")
        assertTrue(Regex("oea_pocket_[A-Za-z0-9_]+").matches(hostile))
        assertFalse(hostile.contains('/'))
        assertEquals(hostile, pocketWebViewSuffix("../../.."))
        assertNotEquals(normal, hostile)
    }

    @Test
    fun navigationAlwaysOffersSelfIntentsAndConsumesThemAfterClose() {
        assertEquals(
            PocketNavigationDisposition.ROUTE_INTERNAL,
            pocketNavigationDisposition(closed = false, internal = true)
        )
        assertEquals(
            PocketNavigationDisposition.CONSUME_CLOSED,
            pocketNavigationDisposition(closed = true, internal = true)
        )
        assertEquals(
            PocketNavigationDisposition.FORWARD_EXTERNAL,
            pocketNavigationDisposition(closed = false, internal = false)
        )
        assertFalse(mayForwardExternalTarget("com.whatsapp", "com.whatsapp", null))
        assertFalse(mayForwardExternalTarget("com.whatsapp", null, "com.whatsapp"))
        assertTrue(mayForwardExternalTarget("com.whatsapp", "com.android.chrome", null))
        // No resolution means an implicit target is unknown, not external.
        assertFalse(mayForwardExternalTarget("com.whatsapp", null, null))
    }

    @Test
    fun implicitIntentsStayInsidePocketOnlyForAnUnambiguousSourceResolution() {
        val source = "com.whatsapp"
        val ownOnly = PocketIntentResolution(
            resolvedPackage = source,
            candidatePackages = listOf(source, source)
        )
        assertTrue(pocketIntentIsInternal(source, null, null, ownOnly))

        val external = PocketIntentResolution("com.android.chrome", listOf("com.android.chrome"))
        assertFalse(pocketIntentIsInternal(source, null, null, external))

        val mixed = PocketIntentResolution(source, listOf(source, "com.android.chrome"))
        assertFalse(
            "a mixed source/external match is not a source-only Pocket route",
            pocketIntentIsInternal(source, null, null, mixed)
        )
        assertFalse(pocketIntentIsInternal(source, null, null, null))
        assertFalse(pocketIntentIsInternal(source, null, null, PocketIntentResolution(source, emptyList())))
        assertFalse(pocketIntentIsInternal(source, null, null, PocketIntentResolution(source, listOf(null))))

        assertFalse(mayForwardExternalTarget(source, null, null, ownOnly))
        assertTrue(mayForwardExternalTarget(source, null, null, external))
        assertFalse(
            "mixed source/external matches must not be forwarded to a real app launch",
            mayForwardExternalTarget(source, null, null, mixed)
        )
        assertFalse(mayForwardExternalTarget(source, null, null))
        val failedLookup = PocketIntentResolution(null, emptyList(), complete = false)
        assertFalse(pocketIntentIsInternal(source, null, null, failedLookup))
        assertFalse(mayForwardExternalTarget(source, null, null, failedLookup))
    }

    @Test
    fun explicitIntentTargetsDoNotNeedPackageManagerResolution() {
        val source = "com.whatsapp"
        assertTrue(pocketIntentIsInternal(source, "$source.MainActivity", null, null))
        assertTrue(pocketIntentIsInternal(source, null, source, null))
        assertFalse(pocketIntentIsInternal(source, "com.android.chrome.MainActivity", null, null))
        assertFalse(pocketIntentIsInternal(source, null, "com.android.chrome", null))
        assertFalse(
            "a source package on either explicit field must fail closed",
            pocketIntentIsInternal(source, "com.android.chrome.MainActivity", source, null)
        )
        assertFalse(
            "a source component must fail closed even with another explicit package",
            pocketIntentIsInternal(source, "$source.MainActivity", "com.android.chrome", null)
        )
        assertFalse(mayForwardExternalTarget(source, "com.android.chrome.MainActivity", source, null))
        assertFalse(mayForwardExternalTarget(source, "$source.MainActivity", "com.android.chrome", null))
    }

    @Test
    fun closingNewestWindowRestoresSurvivingApplicationRouter() {
        val routers = PocketLatestRouter<String>()
        routers.install("float")
        routers.install("full")
        routers.install("full") // duplicate install only brings it forward
        assertEquals(2, routers.size())
        assertEquals("full", routers.current())
        routers.uninstall("full")
        assertEquals("float", routers.current())
        routers.install("split")
        routers.uninstall("float") // removing a background host leaves latest intact
        assertEquals("split", routers.current())
        routers.uninstall("split")
        assertNull(routers.current())
    }

    @Test
    fun paneSizingProducesRealResourceQualifiersAndBoundedRelayouts() {
        assertTrue(PocketGuestSizePolicy.valid(1, 1))
        assertTrue(PocketGuestSizePolicy.valid(8_192, 4_096))
        assertFalse(PocketGuestSizePolicy.valid(0, 100))
        assertFalse(PocketGuestSizePolicy.valid(9_000, 100))
        assertEquals(360, PocketGuestSizePolicy.dp(1_080, 480))
        assertEquals(Configuration.ORIENTATION_LANDSCAPE, PocketGuestSizePolicy.orientation(900, 500))
        assertEquals(Configuration.ORIENTATION_PORTRAIT, PocketGuestSizePolicy.orientation(500, 900))
        assertFalse(PocketGuestSizePolicy.configurationChanged(360, 600, 1, 360, 600, 1))
        assertTrue(PocketGuestSizePolicy.configurationChanged(360, 600, 1, 600, 360, 2))
        val expected = PocketPaneConfiguration.of(1_080, 1_920, 480)
        assertEquals(PocketPaneConfiguration(360, 640, 360, Configuration.ORIENTATION_PORTRAIT, 480), expected)
        assertTrue(expected.matches(360, 640, 360, Configuration.ORIENTATION_PORTRAIT, 480))
        assertFalse(expected.matches(361, 640, 360, Configuration.ORIENTATION_PORTRAIT, 480))
        assertFalse(expected.matches(360, 640, 360, Configuration.ORIENTATION_LANDSCAPE, 480))
        assertFalse(expected.matches(360, 640, 360, Configuration.ORIENTATION_PORTRAIT, 320))
    }

    @Test
    fun heartbeatSendsOneProbeWaitsAndExpiresOnlyAStuckLooper() {
        val heartbeat = PocketGuestHeartbeat(timeoutMs = 20_000)
        assertEquals(PocketHeartbeatDecision.SEND_PING, heartbeat.onTick(1_000))
        assertEquals(PocketHeartbeatDecision.WAIT, heartbeat.onTick(5_000))
        heartbeat.onPong()
        assertEquals(PocketHeartbeatDecision.SEND_PING, heartbeat.onTick(9_000))
        assertEquals(PocketHeartbeatDecision.WAIT, heartbeat.onTick(28_999))
        assertTrue(heartbeat.expired(29_000))
        assertEquals(PocketHeartbeatDecision.EXPIRED, heartbeat.onTick(29_000))
        heartbeat.reset()
        assertFalse(heartbeat.expired(100_000))
        assertEquals(PocketHeartbeatDecision.SEND_PING, heartbeat.onTick(100_000))
    }

    @Test
    fun asynchronousBackHasExactlyOneWinnerAcrossThreads() {
        val completion = PocketBackCompletion()
        assertFalse(completion.isComplete())
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(1)
        val done = CountDownLatch(16)
        val winners = AtomicInteger()
        repeat(16) {
            pool.execute {
                ready.await()
                if (completion.complete()) winners.incrementAndGet()
                done.countDown()
            }
        }
        ready.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, winners.get())
        assertTrue(completion.isComplete())
        assertFalse(completion.complete())
    }

    @Test
    fun recoveredBackIsTerminalWithoutPretendingGuestNavigated() {
        val requests = PocketBackRequests<(PocketBackOutcome) -> Unit>()
        val outcomes = mutableListOf<PocketBackOutcome>()
        requests.start(11L) { outcomes += it }
        val drained = requests.drain()
        assertEquals(1, drained.size)
        assertTrue(drained.single().completion.complete())
        drained.single().value(PocketBackOutcome.RECOVERED)
        assertEquals(listOf(PocketBackOutcome.RECOVERED), outcomes)
        assertEquals(0, requests.size())
        assertNotEquals(PocketBackOutcome.UNHANDLED, outcomes.single())
    }

    @Test
    fun ignoredBackExpiresOnceAndLateReplyCannotWinOrLeak() {
        val requests = PocketBackRequests<String>()
        requests.start(7L, "first")
        requests.start(8L, "second")
        val expired = requests.take(7L)!!
        assertTrue(expired.completion.complete())
        assertEquals("first", expired.value)
        assertNull(requests.take(7L))
        assertFalse(expired.completion.complete())
        assertEquals(1, requests.size())
        val drained = requests.drain()
        assertEquals(listOf("second"), drained.map { it.value })
        assertEquals(0, requests.size())
        assertNull(requests.take(8L))
    }

    @Test
    fun exitMessageFrontLoadsReasonStatusAndPhaseForBoundedFaultRows() {
        val evidence = PocketGuestExitEvidence(
            pid = 426,
            processName = "com.oea.launcher:pocket0",
            kind = PocketGuestExitKind.SIGNALED,
            rawReason = 3,
            status = 9,
            description = "x".repeat(400),
            importance = 100,
            pssKb = 120_000,
            rssKb = 180_000,
            timestampMs = 10_000L
        )
        val message = pocketGuestExitMessage(evidence, "surface-attached-awaiting-first-frame")
        assertTrue(message, message.startsWith("[SIGNALED status=9 phase=surface-attached-awaiting-first-frame]"))
        assertTrue(message.take(240).contains("SIGKILL"))
        assertEquals("unknown", pocketGuestExitMessage(evidence, " \n ").substringAfter("phase=").substringBefore(']'))
    }

    @Test
    fun guestFailureIsBoundedAndCannotMisattributeAnotherRecord() {
        val report = CrashReport(
            recordId = "other",
            stage = Stage.APPLICATION,
            component = "c".repeat(900),
            errorClass = "e".repeat(500),
            message = "m".repeat(3_000),
            frames = List(40) { "f$it".repeat(200) }
        )
        val safe = PocketGuestFailure(report, "p".repeat(300), -4).sanitised("expected")
        assertEquals("expected", safe.report.recordId)
        assertEquals(600, safe.report.component.length)
        assertEquals(300, safe.report.errorClass.length)
        assertEquals(1_500, safe.report.message.length)
        assertEquals(24, safe.report.frames.size)
        assertTrue(safe.report.frames.all { it.length == 400 })
        assertEquals(160, safe.processName.length)
        assertEquals(0, safe.pid)
    }

    @Test
    fun remoteExceptionKeepsGuestFramesAndProcessIdentityInHomeExport() {
        val failure = PocketGuestFailure(
            CrashReport(
                recordId = "w",
                stage = Stage.NAVIGATE,
                component = "navigate",
                errorClass = "java.lang.SecurityException",
                message = "Permission Denial",
                frames = listOf(
                    "com.whatsapp.Main.openCorruptScreen(Main.kt:42)",
                    "Caused by: android.os.RemoteException",
                    "com.whatsapp.Shell.go(Shell.kt:Unknown Source)"
                )
            ),
            processName = "com.oea.launcher:pocket1",
            pid = 12501
        )
        val exported = PocketRemoteException(failure)
        assertTrue(exported.message!!.contains("com.oea.launcher:pocket1"))
        assertTrue(exported.message!!.contains("12501"))
        assertEquals(2, exported.stackTrace.size)
        assertEquals("com.whatsapp.Main", exported.stackTrace[0].className)
        assertEquals("openCorruptScreen", exported.stackTrace[0].methodName)
        assertEquals("Main.kt", exported.stackTrace[0].fileName)
        assertEquals(42, exported.stackTrace[0].lineNumber)
    }

    @Test
    fun appStartupProcessHistoryQueryIsAnsweredWithoutReachingTheSystem() {
        // WorkManager/AndroidX Startup ask this in Application.onCreate with the
        // emulated app's package. Delegating it is what produced
        // "Permission Denial: getHistoricalProcessExitReasons ... requires DUMP".
        assertTrue(isTokenlessProcessHistoryQuery("getHistoricalProcessExitReasons"))
        listOf(
            "finishActivity", "startActivity", "getTasks", "getActivityTokenBelow",
            "getCallingPackage", "isTopOfTask"
        ).forEach { assertFalse(it, isTokenlessProcessHistoryQuery(it)) }
    }

    @Test
    fun onlyTheGuestThatActuallyDiedRetiresTheSlot() {
        val allocator = PocketGuestSlotAllocator(slotCount = 2, quarantineMs = 1_500)
        assertEquals(0, allocator.acquire("s1", "whatsapp", 100)!!.slot)
        // The other slot is leased too, so "nothing available" below can only mean
        // the retired slot is quarantined -- not that the table happened to be full.
        assertEquals(1, allocator.acquire("s2", "gallery", 100)!!.slot)
        // No PID reported yet: nothing to compare against, nothing retired.
        assertFalse(allocator.onGuestProcessEnded("s1", 4242, 110))
        allocator.noteGuestPid("s1", 4242)
        // A late report from a different (older) process must not end this slot.
        assertFalse(allocator.onGuestProcessEnded("s1", 1111, 120))
        assertTrue(allocator.snapshot().any { it.sessionId == "s1" })
        // The guest that really died retires it...
        assertTrue(allocator.onGuestProcessEnded("s1", 4242, 130))
        assertTrue(allocator.snapshot().none { it.sessionId == "s1" })
        // ...and its slot stays out of service until the quarantine expires, so a
        // Retry cannot land on the ClassLoader or native library that just died.
        assertNull(allocator.acquire("s1", "whatsapp", 131))
        assertEquals(0, allocator.acquire("s1", "whatsapp", 1_700)!!.slot)
    }

    @Test
    fun releasingASessionForgetsItsPidSoARecycledSlotCannotBeEndedByIt() {
        val allocator = PocketGuestSlotAllocator(slotCount = 2, quarantineMs = 0)
        allocator.acquire("s1", "whatsapp", 0)
        allocator.noteGuestPid("s1", 777)
        allocator.release("s1", 10)
        allocator.acquire("s2", "gallery", 20)
        assertFalse(allocator.onGuestProcessEnded("s1", 777, 30))
    }
}
