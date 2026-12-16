package com.oea.launcher.pocket

import android.app.NotificationManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class PocketNotificationTest {
    @Test fun cancellationDuringGuestStartup() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val host = instrumentation.targetContext.applicationContext
        // Use the separately installed test APK, never an actual user's app.
        val pkg = instrumentation.context.packageName
        assertNotEquals(host.packageName, pkg)
        val record = PocketStore.PocketRecord("notification_probe", pkg, "$pkg.Main", "Probe")
        val env = PocketEnvironment.create(host, record)
        try {
            // This test process stands in for the disposable single-record guest.
            PocketNotificationCancellation.install(pkg)
            val guest = PocketContext(env.sourceContext, host, env)
            assertEquals(pkg, guest.packageName)
            assertEquals(host.opPackageName, guest.opPackageName)
            val tag = "oea.instrumentation.probe"
            host.getSystemService(NotificationManager::class.java)!!.cancel(tag, 48123)
            // Deliberately fail on the reported Android rejection, even when
            // Pocket's normal crash barrier would contain it.
            try {
                guest.getSystemService(NotificationManager::class.java)!!.cancel(tag, 48123)
                guest.getSystemService(NotificationManager::class.java)!!.cancelAll()
                // Host cancellations still reach the real service.
                host.getSystemService(NotificationManager::class.java)!!.cancel(tag, 48123)
            } catch (error: SecurityException) {
                throw AssertionError(CrashReport.of(record.id, Stage.APPLICATION, error).message, error)
            }
        } finally {
            PocketNotificationCancellation.uninstallForTest()
            instrumentation.runOnMainSync { env.dispose() }
        }
    }
}
