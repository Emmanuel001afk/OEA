package com.oea.launcher.pocket

/**
 * ART keeps native libraries and loaded statics associated with their defining
 * ClassLoader, including after every Activity in a window has closed. A cached
 * loader may therefore be reused only for the exact same installed APK set.
 */
internal enum class PocketLoaderCacheAction { CREATE, REUSE, RESTART_REQUIRED }

internal fun pocketLoaderCacheAction(cachedFingerprint: String?, currentFingerprint: String): PocketLoaderCacheAction =
    when (cachedFingerprint) {
        null -> PocketLoaderCacheAction.CREATE
        currentFingerprint -> PocketLoaderCacheAction.REUSE
        else -> PocketLoaderCacheAction.RESTART_REQUIRED
    }

internal fun pocketApkFingerprint(paths: List<String>, metadata: (String) -> Pair<Long, Long>): String =
    paths.joinToString("|") { path ->
        val (modified, length) = metadata(path)
        "$path@$modified:$length"
    }
