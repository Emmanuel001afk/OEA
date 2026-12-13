package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class OeaCloneBuildProtocolTest {
    @Test
    fun remoteOomAndStackSurviveWithoutParcelableThrowableClasses() {
        val remote = OutOfMemoryError("Failed to allocate a 5242896 byte allocation").apply {
            stackTrace = arrayOf(
                StackTraceElement("com.reandroid.arsc.io.BlockReader", "loadBuffer", "BlockReader.java", 291),
                StackTraceElement("com.oea.launcher.hns.OeaCloneBinaryRewriter", "readTable", "Rewriter.kt", 82)
            )
        }
        val payload = OeaCloneBuildProtocol.encodeFailure(remote)
        assertTrue(payload.outOfMemory)
        assertFalse(payload.stack.contains("OutOfMemoryError"))
        val restored = OeaCloneBuildProtocol.decodeFailure(
            payload.className, payload.message, payload.outOfMemory, payload.stack
        )
        assertTrue(restored is OutOfMemoryError)
        assertEquals(2, restored.stackTrace.size)
        assertEquals("loadBuffer", restored.stackTrace[0].methodName)
        assertEquals("BlockReader.java", restored.stackTrace[0].fileName)
        assertEquals(291, restored.stackTrace[0].lineNumber)
    }

    @Test
    fun wrappedRemoteFailureKeepsItsRootCauseAndMalformedFramesAreIgnored() {
        val wrapped = IllegalStateException("ARSCLib wrapper", IllegalArgumentException("bad string pool"))
        val payload = OeaCloneBuildProtocol.encodeFailure(wrapped)
        assertFalse(payload.outOfMemory)
        assertTrue(payload.message.startsWith("caused by java.lang.IllegalArgumentException: bad string pool"))
        val restored = OeaCloneBuildProtocol.decodeFailure(
            payload.className, payload.message, false, "not a frame\n" + payload.stack
        )
        assertTrue(restored is OeaCloneBuildException)
        assertTrue(restored.message.orEmpty().contains("bad string pool"))
        assertTrue(restored.stackTrace.isNotEmpty())
        assertEquals(null, OeaCloneBuildProtocol.parseFrame("broken"))
    }

    @Test
    fun builderMayRefreshOnlyTheSourceTimestampNeverRecordIdentityOrPlacement() {
        val original = OeaHnsStore.CloneRecord(
            id = "clone_1",
            sourcePackage = "com.example.store",
            sourceClass = ".MainActivity",
            label = "Store",
            installedPackage = "com.oea.hns.c_store",
            homePinned = true,
            sourceLastUpdateTime = 10L
        )
        assertTrue(cloneRecordUpdateIsValid(original, original.copy(sourceLastUpdateTime = 20L)))
        assertFalse(cloneRecordUpdateIsValid(original, original.copy(installedPackage = "evil.package")))
        assertFalse(cloneRecordUpdateIsValid(original, original.copy(homePinned = false)))
        assertFalse(cloneRecordUpdateIsValid(original, original.copy(importedApkPath = "/other.apk")))
    }

    @Test
    fun cloneProductsMustBelongToOneValidatedPerRequestBuildDirectory() {
        val dir = Files.createTempDirectory("oea-clone-protocol").toFile()
        try {
            val root = dir.resolve("record").canonicalFile.apply { mkdirs() }
            val build = root.resolve("build-123e4567-e89b-42d3-a456-426614174000").apply { mkdirs() }
            val apk = build.resolve("base.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertEquals(apk.canonicalFile, OeaCloneBuildProtocol.validatedProduct(root, apk.path))
            val direct = root.resolve("base.apk").apply { writeBytes(byteArrayOf(1)) }
            assertTrue(runCatching { OeaCloneBuildProtocol.validatedProduct(root, direct.path) }.isFailure)
            val escaped = dir.resolve("other.apk").apply { writeBytes(byteArrayOf(1)) }
            val outside = runCatching {
                OeaCloneBuildProtocol.validatedProduct(root, escaped.path)
            }.exceptionOrNull()
            assertTrue(outside is IllegalArgumentException)
            val traversal = runCatching {
                OeaCloneBuildProtocol.validatedProduct(root, root.resolve("../other.apk").path)
            }.exceptionOrNull()
            assertTrue(traversal is IllegalArgumentException)
        } finally {
            dir.deleteRecursively()
        }
    }
}
