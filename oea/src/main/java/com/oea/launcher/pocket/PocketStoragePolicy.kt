package com.oea.launcher.pocket

import java.io.File

/** Pure storage rules behind PocketContext, testable without an Android runtime. */
internal object PocketStoragePolicy {
    fun isDatabaseMainFile(name: String): Boolean =
        !name.endsWith("-journal") && !name.endsWith("-wal") && !name.endsWith("-shm")

    /**
     * Resolves symlinks as well as `..` and rejects every escape from [root].
     *
     * Apps hand absolute names to `getDatabasePath` and friends — AOSP honours
     * them, and Jumia, Gemini, SAI and Device Info all did — but a Pocket can
     * never follow a path into storage this process may not touch. A name that
     * already points inside [root] is the app's own runtime-built file and is
     * returned as it is; any other absolute name is re-based onto [root] by
     * its final segment, which keeps the file in the Pocket instead of
     * killing the session over a path the app is entitled to expect honoured.
     */
    fun child(root: File, name: String): File {
        require(name.isNotBlank()) { "empty file name" }
        require(!name.startsWith('\\')) {
            "absolute paths are not Pocket-relative children"
        }
        val safeRoot = root.apply { mkdirs() }.canonicalFile
        val requested = File(name)
        val result = if (requested.isAbsolute || name.startsWith('/')) {
            val canonical = requested.canonicalFile
            if (canonical.path.startsWith(safeRoot.path + File.separator)) {
                canonical
            } else {
                File(safeRoot, canonical.name).canonicalFile
            }
        } else {
            File(safeRoot, name).canonicalFile
        }
        require(result.path.startsWith(safeRoot.path + File.separator)) {
            "path leaves the Pocket storage directory"
        }
        return result
    }

    /** Keeps File-based preference stores distinct even when filenames match. */
    fun preferenceKey(dataDir: File, requested: File): String {
        val canonical = requested.canonicalFile
        val relative = runCatching {
            canonical.relativeTo(dataDir.canonicalFile).path
        }.getOrDefault(canonical.path)
        return relative.removeSuffix(".xml")
    }
}
