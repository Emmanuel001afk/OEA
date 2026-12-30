package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PocketRuntime's testable half: which side of the loader answers for a
 * class, and the file lists both Android constructors are built from.
 *
 * The delegation rules are the whole ballgame — get them wrong and the app
 * either shadows the platform/host (parent-first where it must not) or runs
 * against OEA's versions of its own dependencies (app-first where it must
 * not). The dalvik constructors themselves are adapters; these tests hold
 * the decisions above them.
 */
class PocketRuntimeTest {

    // ---------------------------------------------------------------- delegation

    @Test
    fun thePlatformAndTheHostAreLoadedOnce() {
        val parentFirst = listOf(
            "java.lang.String",
            "javax.crypto.Cipher",
            "jdk.internal.misc.VM",
            "sun.misc.Unsafe",
            "android.app.Activity",
            "dalvik.system.PathClassLoader",
            "libcore.io.Memory",
            "org.json.JSONObject",
            "com.oea.launcher.hns.OeaHnsStore",
            "com.oea.launcher.pocket.PocketRuntime"
        )
        for (name in parentFirst) {
            assertEquals(
                "$name must be answered by the parent (one copy per process)",
                Delegation.PARENT,
                PocketClassLoaderPolicy.delegationFor(name)
            )
        }
    }

    @Test
    fun androidxIsNotTheFrameworkAndLoadsFromTheApp() {
        // "androidx." must NOT match the "android." prefix — it is a library
        // the app bundles, and parent-first would run it against OEA's copy.
        assertEquals(Delegation.APP, PocketClassLoaderPolicy.delegationFor("androidx.appcompat.app.AppCompatActivity"))
        assertEquals(Delegation.PARENT, PocketClassLoaderPolicy.delegationFor("android.app.Activity"))
    }

    @Test
    fun theAppsOwnCodeAndBundledLibrariesLoadFromTheApp() {
        val appFirst = listOf(
            "com.whatsapp.Main",
            "com.whatsapp.R\$layout", // the JVM inner-class name — literal '$', not a template
            "androidx.core.content.ContextCompat",
            "kotlin.collections.ArrayList",
            "kotlinx.coroutines.Dispatchers",
            "okhttp3.OkHttpClient",
            "com.example.BuildConfig"
        )
        for (name in appFirst) {
            assertEquals(
                "$name must be answered by the app's own dex first",
                Delegation.APP,
                PocketClassLoaderPolicy.delegationFor(name)
            )
        }
    }

    // ---------------------------------------------------------------- file lists

    @Test
    fun dexPathIsBaseThenSplitsInPlatformOrder() {
        val base = File("/data/app/base.apk")
        val splits = listOf(File("/data/app/split_config.arm64.apk"), File("/data/app/split_config.en.apk"))
        val expected = listOf(base, splits[0], splits[1]).joinToString(File.pathSeparator) {
            it.absolutePath
        }
        assertEquals(expected, PocketClassLoaderPolicy.dexPath(base, splits))
        assertEquals(base.absolutePath, PocketClassLoaderPolicy.dexPath(base, emptyList()))
    }

    @Test
    fun dexPathAppendsDeclaredSharedLibrariesAndSkipsMissingOnes() {
        val base = File("/data/app/base.apk")
        val dir = java.nio.file.Files.createTempDirectory("pocket-libs-").toFile()
        try {
            val legacy = File(dir, "org.apache.http.legacy.jar").apply { createNewFile() }
            val absent = File(dir, "absent.jar")
            val path = PocketClassLoaderPolicy.dexPath(
                base, emptyList(), listOf(legacy.absolutePath, absent.absolutePath, "")
            )
            assertEquals(
                listOf(base.absolutePath, legacy.absolutePath).joinToString(File.pathSeparator),
                path
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun assetPathsAreBaseFirstThenSplits() {
        val base = File("/data/app/base.apk")
        val splits = listOf(File("/data/app/split1.apk"), File("/data/app/split2.apk"))
        assertEquals(listOf(base, *splits.toTypedArray()), PocketClassLoaderPolicy.assetPaths(base, splits))
        assertEquals(listOf(base), PocketClassLoaderPolicy.assetPaths(base, emptyList()))
    }

    @Test
    fun theHostIsNeverInTheAppFirstList() {
        // The host APK is appended by createResources after these — the
        // policy list itself is the app's file set only, so a test can pin
        // exactly what the app's package resolves against.
        val paths = PocketClassLoaderPolicy.assetPaths(
            File("/data/app/com.whatsapp-2/base.apk"),
            listOf(File("/data/app/com.whatsapp-2/split_config.arm64.apk"))
        )
        assertTrue(paths.none { it.absolutePath.contains("com.oea") })
        assertEquals(2, paths.size)
    }
    @Test
    fun nativePathsIncludeExtractedDirectoryAndBaseAndSplitsForEachAbi() {
        val base = File("/app/base.apk")
        val split = File("/app/split_config.arm64_v8a.apk")
        val path = PocketClassLoaderPolicy.nativeSearchPath(base, listOf(split), File("/app/lib/arm64"), listOf("arm64-v8a", "arm64-v8a", "../bad"))
        assertEquals(listOf("/app/lib/arm64", "/app/base.apk!/lib/arm64-v8a", "/app/split_config.arm64_v8a.apk!/lib/arm64-v8a").joinToString(File.pathSeparator), path)
        assertEquals(null, PocketClassLoaderPolicy.nativeSearchPath(base, emptyList(), null, emptyList()))
    }

}
