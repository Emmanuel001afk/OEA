package com.oea.launcher.pocket

import java.io.File

/** Pure storage rules behind PocketContext, testable without an Android runtime. */
internal object PocketStoragePolicy {
    fun isDatabaseMainFile(name: String): Boolean =
        !name.endsWith("-journal") && !name.endsWith("-wal") && !name.endsWith("-shm")

    /** Resolves symlinks as well as `..` and rejects every escape from [root]. */
    fun child(root: File, name: String): File {
        require(name.isNotBlank()) { "empty file name" }
        require(!File(name).isAbsolute && !name.startsWith('/') && !name.startsWith('\\')) {
            "absolute paths are not Pocket-relative children"
        }
        val safeRoot = root.apply { mkdirs() }.canonicalFile
        val result = File(safeRoot, name).canonicalFile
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
