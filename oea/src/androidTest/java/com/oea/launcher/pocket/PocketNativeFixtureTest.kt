package com.oea.launcher.pocket

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Owned fixture; never introspects or changes a third-party app. */
class PocketNativeFixtureTest {
    @Test fun nativeRegistrationInInstalledAndPocketLoaders() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pkg = "org.oeatest.nativefixture"
        val latch = CountDownLatch(1)
        var service: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = binder; latch.countDown() }
            override fun onServiceDisconnected(name: ComponentName) { service = null }
        }
        val intent = Intent().setClassName(pkg, "$pkg.BaselineService")
        assertTrue("Install the JNI fixture APK before instrumentation", context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("Fixture service did not connect", latch.await(20, TimeUnit.SECONDS))
            val input = Parcel.obtain()
            val output = Parcel.obtain()
            try {
                assertTrue(service!!.transact(1, input, output, 0))
                output.readException()
                assertEquals(41, output.readInt())
                assertEquals(42, output.readInt())
            } finally { input.recycle(); output.recycle() }
        } finally { context.unbindService(connection) }

        @Suppress("DEPRECATION")
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        val evidenceId = "jni-fixture-test"
        PocketNativeLookupEvidence.start(evidenceId, "fixture")
        // Gradle ABI outputs are standalone APKs, not Android split installs.
        // Use the fixture's unextracted APK as a split-path stand-in, with the
        // host APK as base, to exercise ZIP lookup without a source-loader fallback.
        val fixtureApk = File(info.sourceDir)
        val loader = PocketRuntime.createClassLoader(
            File(context.applicationInfo.sourceDir), listOf(fixtureApk),
            libDir = null, sharedLibraries = emptyList(),
            onNativeLookup = { name, origin -> PocketNativeLookupEvidence.lookup(evidenceId, name, origin) }
        )
        val nativePath = loader.findLibrary("oea_jni_fixture")
        assertNotNull("native library lookup", nativePath)
        assertTrue("expected a library inside the fixture APK: $nativePath", nativePath!!.contains(fixtureApk.absolutePath + "!/lib/"))
        assertTrue(PocketNativeLookupEvidence.lines(evidenceId)[1].contains("oea_jni_fixture=pocket-path"))
        val probe = Class.forName("$pkg.NativeProbe", true, loader)
        assertSame(loader, probe.classLoader)
        probe.getMethod("load").invoke(null)
        assertEquals(41, probe.getMethod("conventional").invoke(null))
        assertEquals(42, probe.getMethod("registered").invoke(null))
        try {
            probe.getMethod("missing").invoke(null)
            fail("Missing native implementation must fail")
        } catch (error: InvocationTargetException) {
            assertTrue(error.targetException is UnsatisfiedLinkError)
        } finally {
            PocketNativeLookupEvidence.clear(evidenceId)
        }
    }
}
