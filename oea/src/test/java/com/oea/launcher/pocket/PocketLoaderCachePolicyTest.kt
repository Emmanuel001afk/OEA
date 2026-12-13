package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PocketLoaderCachePolicyTest {
    @Test
    fun onlyTheExactSameBaseAndSplitSetCanReuseALoader() {
        val paths = listOf("/data/app/example/base.apk", "/data/app/example/split_config.arm64_v8a.apk")
        val original = pocketApkFingerprint(paths) { path -> 100L to path.length.toLong() }
        assertEquals(PocketLoaderCacheAction.CREATE, pocketLoaderCacheAction(null, original))
        assertEquals(PocketLoaderCacheAction.REUSE, pocketLoaderCacheAction(original, original))

        val updatedBase = pocketApkFingerprint(paths) { path ->
            (if (path.endsWith("base.apk")) 200L else 100L) to path.length.toLong()
        }
        val changedSplit = pocketApkFingerprint(paths) { path ->
            100L to (path.length + if (path.contains("split_")) 10 else 0).toLong()
        }
        assertNotEquals(original, updatedBase)
        assertNotEquals(original, changedSplit)
        assertEquals(
            PocketLoaderCacheAction.RESTART_REQUIRED,
            pocketLoaderCacheAction(original, updatedBase)
        )
        assertEquals(
            PocketLoaderCacheAction.RESTART_REQUIRED,
            pocketLoaderCacheAction(original, changedSplit)
        )
    }
}
