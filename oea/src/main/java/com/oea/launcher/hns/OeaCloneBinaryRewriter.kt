package com.oea.launcher.hns

import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.io.BlockReader
import com.reandroid.dex.id.StringId
import com.reandroid.dex.id.TypeId
import com.reandroid.dex.model.DexFile
import com.reandroid.dex.model.DexLayout
import com.reandroid.dex.sections.SectionType
import java.io.File
import java.io.InputStream

/** Coordinated resources.arsc and DEX package-semantic rewriting (ARSCLib 1.4.0). */
internal object OeaCloneBinaryRewriter {
    /** ARSCLib indexes one complete DEX; refuse impossible single-file requests early. */
    const val MAX_DEX_BYTES = 32L * 1024L * 1024L

    data class ResourceResult(val renamedPackages: Int, val changedStrings: Int)
    data class DexResult(val changedStrings: Int, val protectedClassNames: Int)

    fun rewriteResources(
        input: InputStream,
        output: File,
        declaredBytes: Long,
        originalPlan: OeaCloneRewritePlan,
        budget: OeaCloneMemoryBudget.Plan? = null
    ): ResourceResult {
        budget?.let { plan ->
            OeaCloneMemoryBudget.refuseIfTooLarge("resources.arsc", declaredBytes, plan)?.let {
                throw OeaHnsCloneInstall.Failure(it)
            }
        }
        output.delete()
        val table = readTable(input, declaredBytes)
        val packages = table.listPackages().toList()
        require(packages.isNotEmpty()) { "resources.arsc has no package block" }

        val extraMappings = LinkedHashMap<String, String>()
        var renamed = 0
        packages.forEach { pkg ->
            val oldName = pkg.name.orEmpty()
            val shouldRename = packages.size == 1 || oldName == originalPlan.oldPackage ||
                oldName.startsWith(originalPlan.oldPackage + ".")
            if (shouldRename && oldName != "android") {
                val suffix = oldName.removePrefix(originalPlan.oldPackage)
                val newName = if (packages.size == 1) originalPlan.newPackage else originalPlan.newPackage + suffix
                pkg.name = newName
                if (oldName.isNotBlank() && oldName != newName) extraMappings[oldName] = newName
                pkg.libraryInfo.forEachRemaining { library ->
                    if (library.name == oldName) library.name = newName
                }
                renamed++
            }
        }
        require(renamed > 0) {
            "resources.arsc package (${packages.joinToString { it.name.orEmpty() }}) does not match ${originalPlan.oldPackage}"
        }
        val plan = if (extraMappings.isEmpty()) originalPlan else originalPlan.copy(
            literals = originalPlan.literals + extraMappings
        )

        var changedStrings = 0
        val strings = table.tableStringPool
        if (strings != null) {
            for (item in strings) {
                // Replacing a styled string with plain text would discard spans.
                if (item.hasStyle()) continue
                val raw = item.get() ?: continue
                val updated = plan.rewriteLiteral(raw) ?: continue
                item.set(updated)
                changedStrings++
            }
        }
        table.refreshFull()
        output.outputStream().buffered(64 * 1024).use { sink -> table.writeBytes(sink) }

        // Check structure and package identity without constructing a second
        // full ARSC graph beside `table` on a 128 MiB phone heap.
        val names = OeaResourceTableVerifier.packageNames(output)
        check(names.count { it == originalPlan.newPackage || it.startsWith(originalPlan.newPackage + ".") } >= renamed) {
            "resources.arsc read-back did not retain the clone package identity"
        }
        return ResourceResult(renamed, changedStrings)
    }

    /** Keeps the exact input byte[] in a popped stack frame while ARSCLib builds its graph. */
    private fun readTable(input: InputStream, declaredBytes: Long): TableBlock {
        val bytes = OeaCloneHeapPolicy.readExact(input, declaredBytes, "resources.arsc")
        return TableBlock().apply { readBytes(BlockReader(bytes)) }
    }

    fun rewriteDex(
        input: InputStream,
        output: File,
        declaredBytes: Long,
        plan: OeaCloneRewritePlan,
        budget: OeaCloneMemoryBudget.Plan? = null
    ): DexResult {
        val ceiling = budget?.maxDexBytes?.coerceAtMost(MAX_DEX_BYTES) ?: MAX_DEX_BYTES
        require(declaredBytes in 1..ceiling) {
            "DEX is ${if (declaredBytes < 0) "of unknown size" else "${declaredBytes / 1024 / 1024} MB"}; " +
                "OEA's safe per-file rewrite limit on this phone is ${ceiling / 1024 / 1024} MB " +
                "(of ${MAX_DEX_BYTES / 1024 / 1024} MB it will attempt anywhere)"
        }
        output.delete()
        val dex = readDexIfNeeded(input, declaredBytes, plan)
            ?: return DexResult(changedStrings = 0, protectedClassNames = 0)
        try {
            val layouts = dex.map { it as DexLayout }
            val protectedByLayout = HashMap<DexLayout, Pair<Set<Int>, Set<String>>>(layouts.size)
            var protectedCount = 0

            // A TypeId points at a StringId containing a real descriptor. Mutating
            // that shared StringId would rename every reference to the class.
            layouts.forEach { layout ->
                val descriptorIndices = HashSet<Int>()
                val classNames = HashSet<String>()
                val types: com.reandroid.dex.sections.Section<TypeId>? = layout.getSection(SectionType.TYPE_ID)
                if (types != null) {
                    for (type in types) {
                        type.nameId?.index?.let { descriptorIndices += it }
                        descriptorClassName(type.name)?.let {
                            classNames += it
                            protectedCount++
                        }
                    }
                }
                protectedByLayout[layout] = descriptorIndices to classNames
            }

            var changed = 0
            layouts.forEach { layout ->
                val (descriptors, classNames) = protectedByLayout.getValue(layout)
                val strings: com.reandroid.dex.sections.Section<StringId>? = layout.getSection(SectionType.STRING_ID)
                if (strings != null) {
                    for (stringId in strings) {
                        if (stringId.index in descriptors) continue
                        val raw = stringId.string ?: continue
                        val updated = plan.rewriteLiteral(raw, classNames) ?: continue
                        stringId.setString(updated)
                        changed++
                    }
                }
            }
            if (changed == 0) return DexResult(0, protectedCount)
            dex.refreshFull()
            dex.write(output)
            verifyDexEnvelope(output)
            return DexResult(changed, protectedCount)
        } finally {
            dex.close()
        }
    }

    /**
     * Reads once into the exact ZIP-declared size and avoids parsing a DEX at
     * all when no ASCII package/authority token can occur in its string data.
     */
    private fun readDexIfNeeded(
        input: InputStream,
        declaredBytes: Long,
        plan: OeaCloneRewritePlan
    ): DexFile? {
        val bytes = OeaCloneHeapPolicy.readExact(input, declaredBytes, "DEX")
        if (!OeaCloneHeapPolicy.mayContainDexRewrite(bytes, plan)) return null
        return DexFile.read(BlockReader(bytes))
    }

    private fun verifyDexEnvelope(file: File) {
        check(file.isFile && file.length() >= 112L && file.length() <= Int.MAX_VALUE) {
            "DEX writer produced an incomplete file"
        }
        file.inputStream().use { stream ->
            val header = ByteArray(112)
            var at = 0
            while (at < header.size) {
                val read = stream.read(header, at, header.size - at)
                check(read > 0) { "DEX header was truncated" }
                at += read
            }
            val magic = String(header, 0, 8, Charsets.ISO_8859_1)
            check(magic.startsWith("dex\n") && magic.endsWith("\u0000")) { "DEX writer emitted an invalid magic header" }
            fun littleInt(offset: Int): Long = (0 until 4).fold(0L) { value, i ->
                value or ((header[offset + i].toLong() and 0xFF) shl (8 * i))
            }
            check(littleInt(32) == file.length()) { "DEX header file_size does not match the rewritten file" }
            check(littleInt(36) == 0x70L) { "DEX header has an unsupported size" }
            check(littleInt(40) == 0x12345678L) { "DEX header endian check failed" }
            check(littleInt(52) in 112 until file.length()) { "DEX map_list offset is outside the file" }
        }
    }

    /** `Lcom/example/Main;` and array descriptors → protected Java binary names. */
    internal fun descriptorClassName(descriptor: String?): String? {
        if (descriptor.isNullOrBlank()) return null
        val start = descriptor.indexOf('L')
        if (start < 0 || !descriptor.endsWith(';')) return null
        val body = descriptor.substring(start + 1, descriptor.length - 1)
        if (body.isBlank() || body.any { it == '[' || it == '.' }) return null
        return body.replace('/', '.')
    }
}
