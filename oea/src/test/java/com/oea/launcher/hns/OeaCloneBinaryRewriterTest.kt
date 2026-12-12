package com.oea.launcher.hns

import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.dex.common.AccessFlag
import com.reandroid.dex.id.StringId
import com.reandroid.dex.ins.Opcode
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
import java.nio.file.Files

/** Released ARSCLib 1.4.0 read/write round-trips for the coordinated clone engine. */
class OeaCloneBinaryRewriterTest {
    private val targetPackage = "com.oea.hns.c_roundtrip_whatsapp"
    private val plan = OeaCloneRewritePlan(
        "com.whatsapp", targetPackage,
        mapOf(
            "com.whatsapp" to targetPackage,
            "com.whatsapp.fileprovider" to "$targetPackage.fileprovider"
        )
    )

    @Test
    fun dexStringSortKeepsConstStringReferencesAndProtectsRealClasses() {
        val source = DexFile.createDefault()
        val layout = source.orCreateFirst
        val dexClass = layout.getOrCreateClass(TypeKey.parse("Lcom/whatsapp/Main;"))
        dexClass.addAccessFlag(AccessFlag.PUBLIC)
        dexClass.setSuperClass(TypeKey.create("Ljava/lang/Object;"))
        fun stringMethod(name: String, literal: String) {
            val method = dexClass.getOrCreateStaticMethod(
                MethodKey.parse("Lcom/whatsapp/Main;->$name()Ljava/lang/String;")
            )
            method.addAccessFlag(AccessFlag.PUBLIC)
            method.localRegistersCount = 1
            method.parseInstruction("const-string v0, \"$literal\"")
                .createNextFromSmali("return-object v0")
        }
        stringMethod("packageName", "com.whatsapp")
        stringMethod("authority", "com.whatsapp.fileprovider")
        stringMethod("itemUri", "content://com.whatsapp.fileprovider/items/1")
        // A reflection-style class-name literal must remain the real class even
        // though it shares the source package prefix.
        stringMethod("mainClassName", "com.whatsapp.Main")
        source.refreshFull()
        val originalBytes = ByteArrayOutputStream().also { source.write(it) }.toByteArray()
        source.close()

        val dir = Files.createTempDirectory("oea-dex-rewrite").toFile()
        try {
            val output = dir.resolve("classes.dex")
            val result = originalBytes.inputStream().use {
                OeaCloneBinaryRewriter.rewriteDex(it, output, originalBytes.size.toLong(), plan)
            }
            assertEquals(3, result.changedStrings)
            assertTrue(result.protectedClassNames > 0)

            val verify = DexFile.read(output)
            try {
                val allStrings = verify.first().getSection<StringId>(SectionType.STRING_ID)
                    .map { it.string }.toSet()
                assertTrue(targetPackage in allStrings)
                assertTrue("$targetPackage.fileprovider" in allStrings)
                assertTrue("content://$targetPackage.fileprovider/items/1" in allStrings)
                assertTrue("Lcom/whatsapp/Main;" in allStrings)
                assertTrue("com.whatsapp.Main" in allStrings)
                assertFalse("com.whatsapp.fileprovider" in allStrings)

                val instructions = verify.first().dexInstructions.asSequence().toList()
                val referenced = instructions.filter { it.opcode == Opcode.CONST_STRING }
                    .map { (it.key as StringKey).string }.toSet()
                assertEquals(
                    setOf(targetPackage, "$targetPackage.fileprovider",
                        "content://$targetPackage.fileprovider/items/1", "com.whatsapp.Main"),
                    referenced
                )
            } finally {
                verify.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resourcePackageHeaderAndExactTableStringsAreRenamedAndReadable() {
        val table = TableBlock()
        val pkg = table.getOrCreatePackage(0x7f, "com.whatsapp")
        pkg.getOrCreate("", "string", "package_value").setValueAsString("com.whatsapp")
        pkg.getOrCreate("", "string", "authority_value").setValueAsString("com.whatsapp.fileprovider")
        pkg.getOrCreate("", "string", "class_value").setValueAsString("com.whatsapp.Main")
        table.refreshFull()
        val bytes = table.bytes

        val dir = Files.createTempDirectory("oea-arsc-rewrite").toFile()
        try {
            val output = dir.resolve("resources.arsc")
            val result = bytes.inputStream().use {
                OeaCloneBinaryRewriter.rewriteResources(it, output, plan)
            }
            assertEquals(1, result.renamedPackages)
            assertEquals(2, result.changedStrings)
            val verify = TableBlock()
            verify.readBytes(output)
            assertEquals(targetPackage, verify.pickOne().name)
            val strings = verify.tableStringPool.map { it.get() }.toSet()
            assertTrue(targetPackage in strings)
            assertTrue("$targetPackage.fileprovider" in strings)
            assertTrue("com.whatsapp.Main" in strings)
            assertEquals(targetPackage, verify.pickOne().getOrCreate("", "string", "package_value").valueAsString)
            assertEquals("$targetPackage.fileprovider", verify.pickOne().getOrCreate("", "string", "authority_value").valueAsString)
        } finally {
            dir.deleteRecursively()
        }
    }
}
