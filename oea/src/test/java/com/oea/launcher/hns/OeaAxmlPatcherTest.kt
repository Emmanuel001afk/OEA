package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The clone manifest must be a file Android's own parser accepts.
 *
 * The patcher used to emit a string pool whose chunk size was not a multiple of
 * four. That is invisible to every reader in this repository -- including the
 * patcher itself, which round-trips its own output happily -- because nothing
 * here checks alignment. Android does: `validate_chunk` in `ResourceTypes.cpp`
 * rejects any chunk whose headerSize or size is not 4-aligned, so
 * `ResXMLTree::setTo` fails with BAD_TYPE and the installer reports
 *
 *     INSTALL_PARSE_FAILED_UNEXPECTED_EXCEPTION: Failed to parse .../split0:
 *     Corrupt XML binary file.
 *
 * which is exactly what a device said when installing a cloned split APK.
 *
 * The pool's size depends on the length of the package name written into it, so
 * the alignment defect only appears for some package names and hides for others.
 * The tests therefore sweep name lengths across all four residue classes rather
 * than trusting a single fixture to land on a bad one.
 */
class OeaAxmlPatcherTest {

    private fun fixture(): ByteArray {
        val stream = javaClass.getResourceAsStream("/axml/base-manifest.axml")
        assertNotNull("the aapt2 fixture is missing from src/test/resources", stream)
        return requireNotNull(stream).use { it.readBytes() }
    }

    /** Chunk headers as (type, headerSize, size), walked from the file header. */
    private fun chunks(data: ByteArray): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        var at = u16(data, 2)
        while (at + 8 <= data.size) {
            val type = u16(data, at)
            val headerSize = u16(data, at + 2)
            val size = u32(data, at + 4)
            out += Triple(type, headerSize, size)
            if (size < 8 || at + size > data.size) break
            at += size
        }
        return out
    }

    private fun u16(d: ByteArray, at: Int) =
        (d[at].toInt() and 0xFF) or ((d[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(d: ByteArray, at: Int): Int {
        var v = 0
        for (i in 3 downTo 0) v = (v shl 8) or (d[at + i].toInt() and 0xFF)
        return v
    }

    /** Names of every length, so the pool body hits every residue mod 4. */
    private fun packageNames(): List<String> =
        (0..7).map { "com.oea.hns.clone" + "x".repeat(it) }

    @Test
    fun everyChunkThePatcherWritesIsFourByteAlignedForEveryPackageNameLength() {
        val manifest = fixture()
        for (name in packageNames()) {
            val patched = OeaAxmlPatcher.patch(manifest, name)
            assertNotNull("the patcher refused a plain aapt2 manifest for $name", patched)

            val walked = chunks(patched!!.bytes)
            assertTrue("no chunks found in the patched manifest for $name", walked.isNotEmpty())
            val misaligned = walked.filter { (_, headerSize, size) ->
                headerSize % 4 != 0 || size % 4 != 0
            }
            assertTrue(
                "Android rejects unaligned chunks (Corrupt XML binary file) " +
                    "for package $name: $misaligned",
                misaligned.isEmpty()
            )
        }
    }

    @Test
    fun theSweepActuallyVariesTheStringPool() {
        // Guard the guard: the alignment test above only means something if the
        // package name really flows into the pool. Each extra character lengthens
        // the pool body by exactly one byte, so a sweep that produces a single pool
        // size throughout cannot have visited more than one residue class -- and
        // would pass against the broken encoder. After padding the sizes quantize
        // to multiples of four, so two distinct sizes is the proof that at least
        // two residues were reached, and therefore that at least one of them
        // needed padding.
        val manifest = fixture()
        val poolSizes = packageNames().map { name ->
            val patched = OeaAxmlPatcher.patch(manifest, name)!!
            chunks(patched.bytes).first { it.first == 0x0001 }.third
        }
        assertTrue(
            "the sweep never changed the string pool ($poolSizes); it cannot catch the defect",
            poolSizes.distinct().size >= 2
        )
    }

    @Test
    fun thePatchedFileHeaderIsFourByteAlignedToo() {
        val patched = OeaAxmlPatcher.patch(fixture(), "com.oea.hns.clone")!!
        assertEquals(
            "the declared file size must be a multiple of four",
            0,
            u32(patched.bytes, 4) % 4
        )
        assertEquals(
            "the declared size must match the bytes written",
            patched.bytes.size,
            u32(patched.bytes, 4)
        )
    }

    @Test
    fun writeThePatchedManifestForTheIndependentWalker() {
        // The independent validator is Python and lives in tools/, so CI walks this
        // file after the tests have run. It is transcribed from AOSP's own
        // ResXMLTree/ResStringPool, so it does not share whatever misreading the
        // patcher has -- which is how the string-pool size that was not a multiple of
        // four stayed invisible for as long as it did. The tests above can only check
        // what this repository believes about the bytes; the walker checks the bytes.
        val patched = OeaAxmlPatcher.patch(fixture(), "com.oea.hns.clone")!!
        val out = java.io.File(System.getProperty("user.dir"), "build/axml/patched-manifest.axml")
        out.parentFile?.mkdirs()
        out.writeBytes(patched.bytes)
        assertTrue("the patched manifest was not written for the walker", out.isFile)
    }

    private fun permissionFixture(): ByteArray {
        val stream = javaClass.getResourceAsStream("/axml/permission-manifest.axml")
        assertNotNull("the permission fixture is missing from src/test/resources", stream)
        return requireNotNull(stream).use { it.readBytes() }
    }

    @Test
    fun aPermissionTheAppDeclaresIsRenamedEverywhereInTheClone() {
        // A clone is signed with OEA's key, not the developer's. Redeclaring the
        // original app's own permission makes Android refuse the whole install with
        // INSTALL_FAILED_DUPLICATE_PERMISSION, because a permission has one owner and
        // the original app already owns it. Every reference has to move with it.
        val patched = OeaAxmlPatcher.patch(permissionFixture(), "com.oea.hns.clone")
        assertNotNull("the patcher refused a manifest declaring a permission", patched)

        val dump = OeaAxmlPatcher.structure(patched!!.bytes)
        val cloneOwned = "com.oea.hns.clone.com.example.app.OWNED"
        val leftovers = dump.replace(cloneOwned, "")
        assertTrue(
            "the clone still redeclares the original app's permission: $dump",
            !leftovers.contains("com.example.app.OWNED")
        )
        assertTrue("no permission reference was renamed: $dump", dump.contains(cloneOwned))
    }

    @Test
    fun aPermissionAnotherAppOwnsIsLeftAlone() {
        // android.permission.INTERNET belongs to the framework. Renaming it would
        // leave the clone asking for a permission nothing can grant.
        val patched = OeaAxmlPatcher.patch(permissionFixture(), "com.oea.hns.clone")!!
        val dump = OeaAxmlPatcher.structure(patched.bytes)
        assertTrue(
            "a framework permission was renamed: $dump",
            dump.contains("android.permission.INTERNET")
        )
        assertTrue(
            "a framework permission was rewritten to the clone's name: $dump",
            !dump.contains("com.oea.hns.clone.android.permission")
        )
    }

    @Test
    fun thePackageIsStillRenamedAfterPatching() {
        val patched = OeaAxmlPatcher.patch(fixture(), "com.oea.hns.clone")
        assertNotNull(patched)
        assertEquals("com.oea.hns.clone", OeaAxmlPatcher.packageName(patched!!.bytes))
    }

    @Test
    fun theResourceMapAndTheElementsStayAligned() {
        val patched = OeaAxmlPatcher.patch(fixture(), "com.oea.hns.clone")!!
        val walked = chunks(patched.bytes)
        assertTrue("expected a string pool", walked.any { it.first == 0x0001 })
        assertTrue("expected a resource map", walked.any { it.first == 0x0180 })
        assertTrue(
            "expected at least one element",
            walked.any { it.first == 0x0102 || it.first == 0x0103 }
        )
        for ((type, headerSize, size) in walked) {
            assertEquals("chunk 0x${Integer.toHexString(type)} headerSize", 0, headerSize % 4)
            assertEquals("chunk 0x${Integer.toHexString(type)} size", 0, size % 4)
        }
    }

    private fun whatsappFixture(): ByteArray {
        val stream = javaClass.getResourceAsStream("/axml/whatsapp-like-manifest.axml")
        assertNotNull("the WhatsApp-shaped aapt-compatible fixture is missing", stream)
        return requireNotNull(stream).use { it.readBytes() }
    }

    @Test
    fun relativeWhatsAppComponentsAuthoritiesProcessesAndPermissionsMoveTogether() {
        val target = "com.oea.hns.c_test_whatsapp"
        val patched = OeaAxmlPatcher.patch(whatsappFixture(), target)
        assertNotNull(patched)
        val result = patched!!
        val dump = OeaAxmlPatcher.structure(result.bytes)
        assertEquals(target, OeaAxmlPatcher.packageName(result.bytes))
        for (className in listOf(
            "com.whatsapp.App", "com.whatsapp.MainActivity", "com.whatsapp.push.MessageService",
            "com.whatsapp.BootReceiver", "com.whatsapp.providers.FileProvider", "com.whatsapp.TestRunner"
        )) assertTrue("relative component was not expanded: $className\n$dump", dump.contains(className))
        assertTrue(dump.contains("authorities=$target.fileprovider;$target.authority_"))
        assertTrue("sharedUserId must not survive", !dump.contains("sharedUserId="))
        assertTrue(dump.contains("name=$target.action.PUSH"))
        assertTrue(dump.contains(OeaAxmlPatcher.clonePermissionName("com.whatsapp.permission.PUSH", target)))
        assertTrue(dump.contains("process=:push"))
        assertTrue("custom process still points at the source: $dump", !dump.contains("process=com.whatsapp.push"))
        assertTrue("account type meta-data did not follow the package: $dump", dump.contains("value=$target"))
        assertEquals(target, result.literalRewrites["com.whatsapp"])
        assertEquals("$target.fileprovider", result.literalRewrites["com.whatsapp.fileprovider"])
        assertTrue(result.literalRewrites.containsKey("shared.provider"))
        assertEquals(target, OeaCloneRewritePlan.from(listOf(result)).newPackage)

        val out = java.io.File(System.getProperty("user.dir"), "build/axml/patched-whatsapp-manifest.axml")
        out.parentFile?.mkdirs()
        out.writeBytes(result.bytes)
    }

    @Test
    fun secretCloneUsesOnlyOeaPrivateLauncherCategory() {
        val patched = OeaAxmlPatcher.patch(
            whatsappFixture(), "com.oea.hns.c_secret_whatsapp", secretClone = true
        )!!
        val dump = OeaAxmlPatcher.structure(patched.bytes)
        assertTrue(dump.contains(OeaAxmlPatcher.SECRET_CLONE_CATEGORY))
        assertTrue(!dump.contains("name=android.intent.category.LAUNCHER"))
    }

    @Test
    fun relativeActivityInExistingPermissionFixtureIsExpandedToo() {
        val patched = OeaAxmlPatcher.patch(permissionFixture(), "com.oea.hns.clone")!!
        assertTrue(OeaAxmlPatcher.structure(patched.bytes).contains("name=com.example.app.Main"))
    }

}
