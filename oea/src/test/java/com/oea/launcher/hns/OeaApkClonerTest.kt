package com.oea.launcher.hns

import com.oea.launcher.miniapps.OeaApkSignature
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.dex.common.AccessFlag
import com.reandroid.dex.id.StringId
import com.reandroid.dex.key.MethodKey
import com.reandroid.dex.key.StringKey
import com.reandroid.dex.key.TypeKey
import com.reandroid.dex.model.DexFile
import com.reandroid.dex.sections.SectionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Base + split → coordinated binaries → aligned ZIPs → verified v2 signatures. */
class OeaApkClonerTest {
    private fun resource(path: String): ByteArray =
        javaClass.getResourceAsStream(path)!!.use { it.readBytes() }

    private fun tableBytes(): ByteArray {
        val table = TableBlock()
        val pkg = table.getOrCreatePackage(0x7f, "com.whatsapp")
        pkg.getOrCreate("", "string", "package_value").setValueAsString("com.whatsapp")
        pkg.getOrCreate("", "string", "authority_value").setValueAsString("com.whatsapp.fileprovider")
        table.refreshFull()
        return table.bytes
    }

    private fun dexBytes(): ByteArray {
        val dex = DexFile.createDefault()
        val layout = dex.orCreateFirst
        val cls = layout.getOrCreateClass(TypeKey.parse("Lcom/whatsapp/Main;"))
        cls.addAccessFlag(AccessFlag.PUBLIC)
        cls.setSuperClass(TypeKey.create("Ljava/lang/Object;"))
        fun stringMethod(name: String, literal: String) {
            val method = cls.getOrCreateStaticMethod(
                MethodKey.parse("Lcom/whatsapp/Main;->$name()Ljava/lang/String;")
            )
            method.addAccessFlag(AccessFlag.PUBLIC)
            method.localRegistersCount = 1
            method.parseInstruction("const-string v0, \"$literal\"")
                .createNextFromSmali("return-object v0")
        }
        stringMethod("pkg", "com.whatsapp")
        stringMethod("authority", "com.whatsapp.fileprovider")
        stringMethod("itemUri", "content://com.whatsapp.fileprovider/items/1")
        dex.refreshFull()
        val bytes = ByteArrayOutputStream().also { dex.write(it) }.toByteArray()
        dex.close()
        return bytes
    }

    private fun putStored(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        zip.putNextEntry(ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = size
            this.crc = crc.value
        })
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun descriptorOnlyDexBytes(): ByteArray {
        val dex = DexFile.createDefault()
        val cls = dex.orCreateFirst.getOrCreateClass(TypeKey.parse("Lcom/whatsapp/Main;"))
        cls.addAccessFlag(AccessFlag.PUBLIC)
        cls.setSuperClass(TypeKey.create("Ljava/lang/Object;"))
        dex.refreshFull()
        val bytes = ByteArrayOutputStream().also { dex.write(it) }.toByteArray()
        dex.close()
        return bytes
    }

    private fun makeApk(
        file: File, manifest: ByteArray, resources: ByteArray, dex: ByteArray? = null,
        authenticator: ByteArray? = null, storedDex: Boolean = false
    ) {
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(manifest); zip.closeEntry()
            putStored(zip, "resources.arsc", resources)
            if (dex != null) {
                if (storedDex) putStored(zip, "classes.dex", dex)
                else {
                    zip.putNextEntry(ZipEntry("classes.dex")); zip.write(dex); zip.closeEntry()
                }
            }
            if (authenticator != null) {
                zip.putNextEntry(ZipEntry("res/xml/authenticator.xml")); zip.write(authenticator); zip.closeEntry()
            }
            if (dex != null) putStored(zip, "lib/arm64-v8a/libfixture.so", ByteArray(37) { it.toByte() })
            zip.putNextEntry(ZipEntry("META-INF/OLD.RSA")); zip.write(byteArrayOf(1, 2, 3)); zip.closeEntry()
        }
    }

    private fun entry(apk: File, name: String): ByteArray = ZipFile(apk).use { zip ->
        zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
    }

    private fun storedDataOffset(apk: File, wanted: String): Int {
        val bytes = apk.readBytes()
        var at = 0
        fun u16(offset: Int) = (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
        fun i32(offset: Int) = (0 until 4).fold(0) { v, i -> v or ((bytes[offset + i].toInt() and 0xff) shl (8 * i)) }
        while (at + 30 <= bytes.size && i32(at) == 0x04034b50) {
            val nameBytes = u16(at + 26)
            val extraBytes = u16(at + 28)
            val compressed = i32(at + 18)
            val name = String(bytes, at + 30, nameBytes, Charsets.UTF_8)
            val data = at + 30 + nameBytes + extraBytes
            if (name == wanted) {
                assertEquals("stored entry expected for $wanted", 0, u16(at + 8))
                return data
            }
            at = data + compressed
        }
        error("Local entry $wanted not found")
    }

    @Test
    fun filteredDexIsCopiedByteForByteWithItsStoredCrcWhenRewriteEmitsNothing() {
        val dir = Files.createTempDirectory("oea-apk-dex-copy").toFile()
        try {
            val source = dir.resolve("source.apk")
            val originalDex = descriptorOnlyDexBytes()
            makeApk(
                source, resource("/axml/whatsapp-like-manifest.axml"), tableBytes(),
                originalDex, storedDex = true
            )
            val target = OeaAxmlPatcher.clonePackageFor("com.whatsapp", "record-dex-copy")
            val (products, _) = OeaApkCloner.clone(
                splits = listOf(OeaApkCloner.Split("base.apk", source)),
                identity = OeaHnsSigningIdentity.loadOrCreate(dir.resolve("signing")),
                workDir = dir.resolve("work"),
                requestedClonePackage = target
            )
            val apk = products.single().file
            assertTrue(OeaApkSignature.verify(apk).verified)
            assertTrue(originalDex.contentEquals(entry(apk, "classes.dex")))
            ZipFile(apk).use { zip ->
                val clonedDex = zip.getEntry("classes.dex")
                assertEquals(ZipEntry.STORED, clonedDex.method)
                assertEquals(CRC32().apply { update(originalDex) }.value, clonedDex.crc)
                assertEquals(originalDex.size.toLong(), clonedDex.size)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun baseAndSplitCloneWithCoordinatedIdentityAlignmentAndValidSignatures() {
        val dir = Files.createTempDirectory("oea-apk-clone").toFile()
        try {
            val base = dir.resolve("source-base.apk")
            val split = dir.resolve("source-config.en.apk")
            makeApk(
                base, resource("/axml/whatsapp-like-manifest.axml"), tableBytes(), dexBytes(),
                resource("/axml/whatsapp-authenticator.axml")
            )
            makeApk(split, resource("/axml/whatsapp-like-split-manifest.axml"), tableBytes())
            val target = OeaAxmlPatcher.clonePackageFor("com.whatsapp", "record-independent-1")
            val (products, report) = OeaApkCloner.clone(
                splits = listOf(OeaApkCloner.Split("base.apk", base), OeaApkCloner.Split("config.en.apk", split)),
                identity = OeaHnsSigningIdentity.loadOrCreate(dir.resolve("signing")),
                workDir = dir.resolve("work"),
                requestedClonePackage = target
            )
            assertEquals(target, report.clonePackage)
            assertEquals(listOf("base.apk", "config.en.apk"), products.map { it.splitName })
            assertEquals(2, products.size)
            products.forEach { product ->
                val signature = OeaApkSignature.verify(product.file)
                assertTrue(signature.error.orEmpty(), signature.verified)
                assertEquals(2, signature.scheme)
                assertEquals(target, OeaAxmlPatcher.packageName(entry(product.file, "AndroidManifest.xml")))
                val table = TableBlock().also { block ->
                    entry(product.file, "resources.arsc").inputStream().use { block.readBytes(it) }
                }
                assertEquals(target, table.pickOne().name)
                assertEquals(0, storedDataOffset(product.file, "resources.arsc") % 4)
                ZipFile(product.file).use { assertFalse(it.getEntry("META-INF/OLD.RSA") != null) }
            }
            val baseProduct = products.first().file
            assertEquals(0, storedDataOffset(baseProduct, "lib/arm64-v8a/libfixture.so") % (16 * 1024))
            val xmlDump = OeaAxmlPatcher.structure(entry(baseProduct, "res/xml/authenticator.xml"))
            assertTrue(xmlDump.contains("accountType=$target"))
            val dex = DexFile.read(entry(baseProduct, "classes.dex"))
            try {
                val strings = dex.first().getSection<StringId>(SectionType.STRING_ID).map { it.string }.toSet()
                assertTrue(target in strings)
                assertTrue("$target.fileprovider" in strings)
                assertTrue("Lcom/whatsapp/Main;" in strings)
            } finally {
                dex.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
