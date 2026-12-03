package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The APK reader's manifest decoder and its permission warnings.
 *
 * The warnings are the part worth pinning: they are the sentences a user reads
 * before installing, so a permission that stops producing a warning is a
 * regression in safety even though nothing crashes.
 */
class OeaApkTest {

    // ------------------------------------------------------------ the warnings

    @Test
    fun aSmsPermissionIsCalledWhatItIs() {
        val summary = OeaApk.Summary(permissions = listOf("android.permission.SEND_SMS"))
        val warnings = summary.warnings()
        assertEquals(1, warnings.size)
        assertEquals("android.permission.SEND_SMS", warnings[0].first)
        assertTrue(warnings[0].second.contains("text messages"))
    }

    @Test
    fun everyPermissionThatMattersProducesAWarning() {
        val dangerous = listOf(
            "android.permission.SEND_SMS",
            "android.permission.READ_CONTACTS",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.QUERY_ALL_PACKAGES"
        )
        dangerous.forEach { permission ->
            val summary = OeaApk.Summary(permissions = listOf(permission))
            assertEquals("$permission should warn", 1, summary.warnings().size)
        }
    }

    @Test
    fun anOrdinaryPermissionIsNotAWarning() {
        val summary = OeaApk.Summary(permissions = listOf("android.permission.INTERNET"))
        assertTrue(summary.isUnremarkable)
        assertTrue(summary.warnings().isEmpty())
    }

    @Test
    fun aPermissionOeaDoesNotKnowIsStillMentioned() {
        // An unrecognised permission could be anything, including something new
        // and invasive. Silence would be the wrong default.
        val summary = OeaApk.Summary(permissions = listOf("com.example.NEW_POWER"))
        assertEquals(1, summary.warnings().size)
        assertTrue(summary.warnings()[0].second.contains("does not recognise"))
    }

    @Test
    fun aLabelThatIsAResourceReferenceFallsBackToThePackageName() {
        // Most APKs name their app "@string/app_name", which is an index into
        // resources.arsc. Showing that to a user is worse than showing the package.
        assertEquals("com.example.demo", OeaApk.readableLabel("@string/app_name", "com.example.demo"))
        assertEquals("Demo App", OeaApk.readableLabel("Demo App", "com.example.demo"))
        assertEquals("com.example.demo", OeaApk.readableLabel("", "com.example.demo"))
    }

    // ------------------------------------------------------------- the decoder

    @Test
    fun somethingThatIsNotAManifestIsRefused() {
        val summary = OeaApk.summary("plain text, not binary xml".toByteArray())
        // Either it finds no root or it reports an error; it must not invent facts.
        assertTrue(summary.error != null || summary.packageName.isEmpty())
    }

    @Test
    fun anEmptyFileIsAnError() {
        val summary = OeaApk.summary(ByteArray(0))
        assertFalse(summary.isApk)
        assertTrue(summary.error!!.isNotEmpty())
    }

    @Test
    fun aSummaryWithNoErrorIsAnApk() {
        assertTrue(OeaApk.Summary(packageName = "com.example.demo").isApk)
        assertFalse(OeaApk.Summary(error = "not an app").isApk)
    }

    @Test
    fun noPermissionsMeansNothingToWarnAbout() {
        val summary = OeaApk.Summary(packageName = "com.example.quiet")
        assertNull(summary.permissions.firstOrNull())
        assertTrue(summary.isUnremarkable)
    }
}
