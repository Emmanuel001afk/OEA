package com.oea.launcher.hns

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Rewrites a compiled AndroidManifest.xml (Android's binary XML, "AXML") so the
 * package inside becomes an H&S clone instead of the original app.
 *
 * What the rewrite does
 * ---------------------
 *   - `<manifest package="…">` becomes the clone's package;
 *   - `android:sharedUserId` is dropped (a clone must never join the original's
 *     Linux uid — two apps signed with different certificates may not share one,
 *     and this is the most common reason a repack refuses to install);
 *   - `<provider android:authorities>` values that embed the old package are
 *     rewritten so they cannot collide with the original app's providers, which
 *     is an install-time hard error on every Android version;
 *   - every `<activity>` and `<activity-alias>` gains `android:allowEmbedded="true"`
 *     and `android:resizeableActivity="true"`, and `<application>` gains
 *     `android:resizeableActivity="true"`. `allowEmbedded` is the single attribute
 *     that lets Android place a real activity on a display OEA owns — without it a
 *     clone is just another app OEA cannot host, which is exactly the position a
 *     normal app is already in.
 *
 * The rewrite is append-only on the string pool: original strings keep their
 * indices, so everything holding an index — attributes, namespace declarations,
 * the resource map — stays valid untouched. New strings are appended and the
 * resource map is extended to cover them.
 *
 * Pure JVM: no Android imports, so the whole thing is unit-tested on the JVM.
 * If the manifest is not a shape this code can parse and re-emit exactly, the
 * call returns null and the clone is aborted *before* signing or installation
 * rather than after producing a corrupt APK.
 */
internal object OeaAxmlPatcher {

    // ------------------------------------------------------------ chunk ids

    private const val CHUNK_FILE = 0x0003
    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_RESOURCE_MAP = 0x0180
    private const val CHUNK_START_NAMESPACE = 0x0100
    private const val CHUNK_END_NAMESPACE = 0x0101
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val CHUNK_END_ELEMENT = 0x0103

    private const val FLAG_UTF8 = 0x00000100

    /** Res_value types this code reads or writes. */
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_BOOLEAN = 0x12

    /** An attribute with no namespace (`package`, `name`, `split`). */
    private const val NO_NS = -1
    /** An attribute whose value is not a string reference. */
    private const val NO_RAW = -1
    private const val ATTR_SIZE = 20

    /**
     * AOSP `core/res/res/values/public-final.xml`:
     * `android:allowEmbedded` and `android:resizeableActivity`. The ids are
     * written literally rather than read from `android.R.attr` so this file
     * stays free of Android imports and testable on a plain JVM.
     */
    const val ATTR_ALLOW_EMBEDDED = 0x010103f5
    const val ATTR_RESIZEABLE_ACTIVITY = 0x010104f6

    /** The namespace URI every framework `android:` attribute lives in. */
    const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    /** The package every H&S clone is installed under. */
    const val CLONE_PACKAGE_ROOT = "com.oea.hns."

    private val PACKAGE_NAME = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")

    /** Elements that declare a permission the app itself owns. */
    private val PERMISSION_DECLARING_ELEMENTS =
        setOf("permission", "permission-group", "permission-tree")

    /**
     * Attributes that *refer* to a permission by name rather than declaring one.
     *
     * `android:name` is deliberately absent: on most elements it names a class, and
     * renaming a class name because it happened to equal a permission name would
     * break the app.
     */
    private val PERMISSION_REFERENCE_ATTRIBUTES =
        setOf("permission", "readPermission", "writePermission", "permissionGroup")

    // ------------------------------------------------------------ result

    data class Result(
        val bytes: ByteArray,
        val oldPackage: String,
        val newPackage: String,
        /** Human-readable report lines, shown in the clone's diagnostics. */
        val notes: List<String>
    )

    // ============================================================ naming

    /**
     * Deterministic clone package name for [sourcePackage]. [variant] > 1
     * produces a distinct second clone of the same app. Deterministic means the
     * same source app always maps to the same clone, so re-cloning after an
     * uninstall reinstalls over the same identity instead of piling up.
     */
    fun suggestedClonePackage(sourcePackage: String, variant: Int = 1): String {
        val segment = sourcePackage.substringAfterLast('.').lowercase()
            .map { if (it in 'a'..'z' || it in '0'..'9') it else null }
            .filterNotNull()
            .joinToString("")
            .takeLast(18)
            .let { if (it.firstOrNull()?.isLetter() == true) it else "app$it" }
            .ifBlank { "app" }
        val seed = if (variant <= 1) sourcePackage else "$sourcePackage#$variant"
        val digest = MessageDigest.getInstance("SHA-1").digest(seed.toByteArray(Charsets.UTF_8))
        val tag = digest.take(3).joinToString("") { "%02x".format(it) }
        return "$CLONE_PACKAGE_ROOT${segment}_$tag"
    }

    /** True when [value] is shaped like a package name rather than junk. */
    fun isValidPackageName(value: String): Boolean = PACKAGE_NAME.matches(value)

    /**
     * The name a clone gives to a permission the original app declared.
     *
     * Prefixed with the clone's own package, so it cannot collide with the original
     * app's permission, with another clone's, or with anything else on the phone.
     */
    fun clonePermissionName(declared: String, clonePackage: String): String =
        "$clonePackage.$declared"

    // ============================================================ patching

    /**
     * Patches [manifest] so it declares [newPackage]. The original package is
     * read from the `<manifest>` element itself, never from the caller.
     *
     * Returns null when the file cannot be safely rewritten.
     */
    fun patch(manifest: ByteArray, newPackage: String): Result? {
        if (!isValidPackageName(newPackage)) return null
        val parsed = ParsedFile.parse(manifest) ?: return null
        val oldPackage = parsed.packageName ?: return null
        val notes = ArrayList<String>()
        val edit = parsed.buildEdit(oldPackage, newPackage, notes)
        return Result(parsed.encode(edit), oldPackage, newPackage, notes)
    }

    /** Reads just the declared package; used for split APKs and APK import. */
    fun packageName(manifest: ByteArray): String? = ParsedFile.parse(manifest)?.packageName

    /**
     * Human-readable dump of elements and attribute names. Only compiled-manifest
     * tooling (tests, diagnostics) uses this; never the install path.
     */
    internal fun structure(bytes: ByteArray): String {
        val parsed = ParsedFile.parse(bytes) ?: return "<unreadable>"
        val pool = parsed.strings
        val out = StringBuilder()
        for (chunk in parsed.chunks) {
            if (chunk !is Chunk.Element) continue
            out.append('<').append(chunk.name)
            for (attr in chunk.attributes) {
                out.append(' ').append(attr.name)
                val raw = pool.getOrNull(attr.rawValueIdx)
                if (raw != null) out.append('=').append(raw)
                else if (attr.valueType == TYPE_INT_BOOLEAN) {
                    out.append('=').append(if (attr.valueData != 0L) "true" else "false")
                }
            }
            out.append(">\n")
        }
        return out.toString()
    }

    // ============================================================ model

    private sealed interface Chunk {
        /** A chunk we never need to interpret; copied through verbatim. */
        data class Raw(val bytes: ByteArray) : Chunk

        data class Namespace(
            val type: Int,
            val nsIdx: Int,
            val nameIdx: Int,
            val lineNumber: Int,
            val comment: Long
        ) : Chunk

        data class Element(
            val name: String,
            val nameIdx: Int,
            val nsIdx: Int,
            val lineNumber: Int,
            val attributes: List<Attribute>
        ) : Chunk

        data class EndElement(
            val nameIdx: Int,
            val nsIdx: Int,
            val lineNumber: Int
        ) : Chunk
    }

    private data class Attribute(
        val nsIdx: Int,
        val name: String,
        val nameIdx: Int,
        val rawValueIdx: Int,
        val valueType: Int,
        val valueData: Long
    )

    private class Edit(
        val chunks: List<Chunk>,
        val strings: List<String>,
        val resourceMap: IntArray
    )

    /** Appends to the original pool; existing indices never change. */
    private class PoolEditor(original: List<String>) {
        private val base = original.toList()
        private val appended = ArrayList<String>()
        private val index = HashMap<String, Int>(base.size + 8).apply {
            base.forEachIndexed { i, s -> if (s !in this) put(s, i) }
        }

        val size: Int get() = base.size + appended.size

        fun findOrAdd(value: String): Int {
            index[value]?.let { return it }
            val idx = base.size + appended.size
            appended += value
            index[value] = idx
            return idx
        }

        fun all(): List<String> = base + appended
    }

    private fun rewriteAuthorities(value: String, oldPackage: String, newPackage: String): String =
        value.split(';').joinToString(";") { segment ->
            if (segment.contains(oldPackage)) segment.replace(oldPackage, newPackage) else segment
        }

    // ============================================================ the file

    private class ParsedFile private constructor(
        val chunks: List<Chunk>,
        val strings: List<String>,
        val resourceMap: IntArray,
        val packageName: String?
    ) {

        fun buildEdit(oldPackage: String, newPackage: String, notes: MutableList<String>): Edit {
            val pool = PoolEditor(strings)
            val androidNsIdx = pool.findOrAdd(ANDROID_NS)
            val allowEmbeddedIdx = pool.findOrAdd("allowEmbedded")
            val resizeableIdx = pool.findOrAdd("resizeableActivity")
            val newPackageIdx = pool.findOrAdd(newPackage)

            var activitiesPatched = 0
            var providersPatched = 0
            var permissionsRenamed = 0
            var removedSharedUserId = false

            // The permissions this app declares for itself.
            //
            // A clone is signed with OEA's key, not the developer's. If it redeclares
            // the original app's own permissions, Android refuses the entire install:
            //
            //   INSTALL_FAILED_DUPLICATE_PERMISSION (-112)
            //
            // because a permission has exactly one owner and the original app already
            // owns these. The clone therefore has to own its own permissions, under
            // names nothing else on the phone has. Collecting them first means the
            // declarations and every reference to them can be renamed together.
            val declaredPermissions = LinkedHashMap<String, String>()
            for (chunk in chunks) {
                if (chunk !is Chunk.Element) continue
                if (chunk.name !in PERMISSION_DECLARING_ELEMENTS) continue
                val nameAttr = chunk.attributes.firstOrNull {
                    it.nsIdx == androidNsIdx && it.name == "name" && it.valueType == TYPE_STRING
                } ?: continue
                val declared = strings.getOrNull(nameAttr.rawValueIdx) ?: continue
                declaredPermissions[declared] = clonePermissionName(declared, newPackage)
            }

            /**
             * Rewrites the attributes in [which] whose value names one of the app's
             * own permissions. Returns the same list when nothing matched, so callers
             * can tell whether anything changed.
             */
            fun renamePermissionReferences(attrs: List<Attribute>, which: Set<String>): List<Attribute> {
                if (declaredPermissions.isEmpty()) return attrs
                var changed = false
                val out = ArrayList<Attribute>(attrs.size)
                for (attr in attrs) {
                    if (attr.nsIdx == androidNsIdx && attr.name in which &&
                        attr.valueType == TYPE_STRING
                    ) {
                        val value = strings.getOrNull(attr.rawValueIdx)
                        val renamed = value?.let { declaredPermissions[it] }
                        if (renamed != null) {
                            val idx = pool.findOrAdd(renamed)
                            out += attr.copy(rawValueIdx = idx, valueData = idx.toLong())
                            changed = true
                            permissionsRenamed++
                            continue
                        }
                    }
                    out += attr
                }
                return if (changed) out else attrs
            }

            val newChunks = ArrayList<Chunk>(chunks.size)
            for (chunk in chunks) {
                if (chunk !is Chunk.Element) {
                    newChunks += chunk
                    continue
                }
                var attrs = chunk.attributes

                when (chunk.name) {
                    // The declarations themselves, so the clone owns permissions
                    // under names the original app cannot also own.
                    "permission", "permission-group", "permission-tree" -> {
                        attrs = renamePermissionReferences(attrs, setOf("name"))
                    }
                    // And the requests for them. `android:name` is a class name on
                    // most elements, which is why the generic pass below leaves it
                    // alone -- but on these two it is the permission being requested,
                    // and a request for the original name would go unanswered.
                    "uses-permission", "uses-permission-sdk-23" -> {
                        attrs = renamePermissionReferences(attrs, setOf("name"))
                    }
                    "manifest" -> {
                        val out = ArrayList<Attribute>(attrs.size)
                        for (attr in attrs) {
                            if (attr.nsIdx == androidNsIdx && attr.name == "sharedUserId") {
                                removedSharedUserId = true
                                continue
                            }
                            if (attr.nsIdx == NO_NS && attr.name == "package" && attr.valueType == TYPE_STRING) {
                                out += attr.copy(rawValueIdx = newPackageIdx, valueData = newPackageIdx.toLong())
                                continue
                            }
                            out += attr
                        }
                        attrs = out
                    }
                    // A provider authority must be unique on the device. Apps
                    // routinely build theirs from their own package name, which a
                    // clone would collide with — Android refuses the install.
                    "provider" -> {
                        val out = ArrayList<Attribute>(attrs.size)
                        for (attr in attrs) {
                            if (attr.nsIdx == androidNsIdx && attr.name == "authorities" &&
                                attr.valueType == TYPE_STRING
                            ) {
                                val value = strings.getOrNull(attr.rawValueIdx)
                                if (value != null) {
                                    val updated = rewriteAuthorities(value, oldPackage, newPackage)
                                    if (updated != value) {
                                        val idx = pool.findOrAdd(updated)
                                        out += attr.copy(rawValueIdx = idx, valueData = idx.toLong())
                                        providersPatched++
                                        notes += "provider authority: $value -> $updated"
                                        continue
                                    }
                                }
                            }
                            out += attr
                        }
                        attrs = out
                    }
                }

                // A component can be guarded by one of the app's own permissions
                // (`android:permission`, `android:readPermission`, …). Those references
                // have to follow the renamed declarations, or the component would be
                // protected by a permission that no longer exists and nothing could
                // reach it.
                attrs = renamePermissionReferences(attrs, PERMISSION_REFERENCE_ATTRIBUTES)

                val embeddable = chunk.name == "activity" || chunk.name == "activity-alias"
                val resizeable = embeddable || chunk.name == "application"
                if (embeddable || resizeable) {
                    fun has(name: String) = attrs.any { it.nsIdx == androidNsIdx && it.name == name }
                    val add = ArrayList<Attribute>(2)
                    if (embeddable && !has("allowEmbedded")) {
                        add += Attribute(
                            androidNsIdx, "allowEmbedded", allowEmbeddedIdx, NO_RAW, TYPE_INT_BOOLEAN, 0xFFFFFFFFL
                        )
                        activitiesPatched++
                    }
                    if (resizeable && !has("resizeableActivity")) {
                        add += Attribute(
                            androidNsIdx, "resizeableActivity", resizeableIdx, NO_RAW, TYPE_INT_BOOLEAN, 0xFFFFFFFFL
                        )
                    }
                    if (add.isNotEmpty()) attrs = attrs + add
                }

                newChunks += Chunk.Element(chunk.name, chunk.nameIdx, chunk.nsIdx, chunk.lineNumber, attrs)
            }

            val finalStrings = pool.all()

            // AAPT2 writes one resource-map entry per pool string, with the
            // framework attribute id where there is one. Extend it so the two
            // names we just appended resolve to their real ids; without that,
            // the framework's native attribute lookup cannot see them.
            val finalMap = IntArray(finalStrings.size) { idx ->
                if (idx < resourceMap.size) resourceMap[idx] else 0
            }
            if (finalMap[allowEmbeddedIdx] == 0) finalMap[allowEmbeddedIdx] = ATTR_ALLOW_EMBEDDED
            if (finalMap[resizeableIdx] == 0) finalMap[resizeableIdx] = ATTR_RESIZEABLE_ACTIVITY

            notes += "package: $oldPackage -> $newPackage"
            if (removedSharedUserId) notes += "android:sharedUserId removed (a clone has its own Linux identity)"
            notes += "$activitiesPatched activit${if (activitiesPatched == 1) "y" else "ies"} made " +
                "embeddable and resizeable"
            if (providersPatched > 0) notes += "$providersPatched provider authorit" +
                "${if (providersPatched == 1) "y" else "ies"} rewritten"

            if (permissionsRenamed > 0) notes += "$permissionsRenamed permission reference" +
                "${if (permissionsRenamed == 1) "" else "s"} renamed to the clone's own " +
                "(the original app owns ${declaredPermissions.keys.joinToString(", ")})"

            return Edit(newChunks, finalStrings, finalMap)
        }

        fun encode(edit: Edit): ByteArray {
            val poolBytes = encodeStringPool(edit.strings)
            val mapBytes = encodeResourceMap(edit.resourceMap)

            var total = 8 + poolBytes.size + mapBytes.size
            for (chunk in edit.chunks) {
                total += when (chunk) {
                    is Chunk.Raw -> chunk.bytes.size
                    is Chunk.Namespace -> 8 + 16
                    is Chunk.Element -> 8 + 28 + chunk.attributes.size * ATTR_SIZE
                    is Chunk.EndElement -> 8 + 16
                }
            }

            val out = ByteArrayOutputStream(total)
            put16(out, CHUNK_FILE); put16(out, 8); put32(out, total.toLong())
            out.write(poolBytes)
            out.write(mapBytes)
            for (chunk in edit.chunks) writeChunk(out, chunk)
            return out.toByteArray()
        }

        private fun writeChunk(out: ByteArrayOutputStream, chunk: Chunk) {
            when (chunk) {
                is Chunk.Raw -> out.write(chunk.bytes)
                is Chunk.Namespace -> {
                    put16(out, chunk.type); put16(out, 16); put32(out, (8 + 16).toLong())
                    put32(out, chunk.lineNumber.toLong()); put32(out, chunk.comment)
                    put32(out, chunk.nsIdx.toLong()); put32(out, chunk.nameIdx.toLong())
                }
                is Chunk.Element -> {
                    put16(out, CHUNK_START_ELEMENT); put16(out, 16)
                    put32(out, (8 + 28 + chunk.attributes.size * ATTR_SIZE).toLong())
                    put32(out, chunk.lineNumber.toLong())
                    put32(out, 0xFFFFFFFFL)                       // comment: none
                    put32(out, chunk.nsIdx.toLong()); put32(out, chunk.nameIdx.toLong())
                    put16(out, 20)                                // attributeStart
                    put16(out, ATTR_SIZE)                         // attributeSize
                    put16(out, chunk.attributes.size)             // attributeCount
                    put16(out, 0); put16(out, 0); put16(out, 0)   // id/class/style index
                    for (attr in chunk.attributes) {
                        put32(out, attr.nsIdx.toLong())
                        put32(out, attr.nameIdx.toLong())
                        put32(out, attr.rawValueIdx.toLong())
                        put16(out, 8)                              // Res_value size
                        put8(out, 0)                               // res0
                        put8(out, attr.valueType)
                        put32(out, attr.valueData)
                    }
                }
                is Chunk.EndElement -> {
                    put16(out, CHUNK_END_ELEMENT); put16(out, 16); put32(out, (8 + 16).toLong())
                    put32(out, chunk.lineNumber.toLong())
                    put32(out, 0xFFFFFFFFL)
                    put32(out, chunk.nsIdx.toLong()); put32(out, chunk.nameIdx.toLong())
                }
            }
        }

        private fun encodeStringPool(strings: List<String>): ByteArray {
            val body = ByteArrayOutputStream()
            val offsets = IntArray(strings.size)
            for (i in strings.indices) {
                offsets[i] = body.size()
                encodeUtf8String(body, strings[i])
            }
            val stringsStart = 28 + strings.size * 4
            // AOSP's validate_chunk() rejects any chunk whose headerSize or size is
            // not a multiple of 4 (ResXMLTree::setTo then fails with BAD_TYPE, which
            // surfaces to the installer as "Corrupt XML binary file"). aapt2 always
            // pads the pool to a 4-byte boundary; do the same, padding with NULs
            // after the last string, which no offset can reach.
            val unpadded = stringsStart + body.size()
            val size = (unpadded + 3) and 3.inv()
            val out = ByteArrayOutputStream(size)
            put16(out, CHUNK_STRING_POOL); put16(out, 28); put32(out, size.toLong())
            put32(out, strings.size.toLong())   // stringCount
            put32(out, 0)                       // styleCount
            put32(out, FLAG_UTF8.toLong())      // flags: UTF-8, like aapt2
            put32(out, stringsStart.toLong())   // stringsStart
            put32(out, 0)                       // stylesStart
            for (off in offsets) put32(out, off.toLong())
            out.write(body.toByteArray())
            for (i in 0 until (size - unpadded)) out.write(0)
            return out.toByteArray()
        }

        /**
         * Binary-XML UTF-8 string: UTF-16 code-unit count, UTF-8 byte count,
         * the bytes, then a NUL — the layout `ResStringPool` decodes.
         */
        private fun encodeUtf8String(out: ByteArrayOutputStream, value: String) {
            val utf8 = value.toByteArray(Charsets.UTF_8)
            writePackedLength(out, value.length)
            writePackedLength(out, utf8.size)
            out.write(utf8)
            out.write(0)
        }

        private fun writePackedLength(out: ByteArrayOutputStream, length: Int) {
            if (length >= 0x80) {
                out.write(0x80 or ((length shr 8) and 0x7F))
                out.write(length and 0xFF)
            } else {
                out.write(length)
            }
        }

        private fun encodeResourceMap(map: IntArray): ByteArray {
            val out = ByteArrayOutputStream(8 + map.size * 4)
            put16(out, CHUNK_RESOURCE_MAP); put16(out, 8); put32(out, (8 + map.size * 4).toLong())
            for (id in map) put32(out, id.toLong() and 0xFFFFFFFFL)
            return out.toByteArray()
        }

        companion object {
            fun parse(data: ByteArray): ParsedFile? {
                if (data.size < 12) return null
                if (u16(data, 0) != CHUNK_FILE) return null
                val headerSize = u16(data, 2)
                if (headerSize < 8 || headerSize > 64) return null

                var strings: List<String>? = null
                var resourceMap = IntArray(0)
                val chunks = ArrayList<Chunk>()
                var pos = headerSize

                while (pos + 8 <= data.size) {
                    val chunkStart = pos
                    val type = u16(data, pos)
                    val chHeaderSize = u16(data, pos + 2)
                    val chunkSize = u32(data, pos + 4)
                    if (chunkSize < 8 || chHeaderSize < 8 || chunkSize < chHeaderSize) return null
                    if (chunkStart + chunkSize > data.size) return null
                    val bodyStart = chunkStart + chHeaderSize

                    when (type) {
                        CHUNK_STRING_POOL -> {
                            strings = parseStringPool(data, chunkStart) ?: return null
                        }
                        CHUNK_RESOURCE_MAP -> {
                            val count = ((chunkSize - chHeaderSize) / 4).toInt()
                            if (count < 0) return null
                            resourceMap = IntArray(count) { i -> u32(data, bodyStart + i * 4).toInt() }
                        }
                        CHUNK_START_ELEMENT -> {
                            val pool = strings ?: return null
                            val lineNumber = u32(data, chunkStart + 8).toInt()
                            val nsIdx = u32(data, bodyStart).toInt()
                            val nameIdx = u32(data, bodyStart + 4).toInt()
                            val attrStart = u16(data, bodyStart + 8)
                            val attrSize = u16(data, bodyStart + 10)
                            val attrCount = u16(data, bodyStart + 12)
                            if (attrSize < ATTR_SIZE || attrStart < 0) return null
                            val attrsStart = bodyStart + attrStart
                            if (attrsStart + attrCount.toLong() * attrSize > data.size) return null
                            val attributes = ArrayList<Attribute>(attrCount)
                            for (i in 0 until attrCount) {
                                val a = attrsStart + i * attrSize
                                val aNs = u32(data, a).toInt()
                                val aName = u32(data, a + 4).toInt()
                                val aRaw = u32(data, a + 8).toInt()
                                val aType = data[a + 15].toInt() and 0xFF
                                val aData = u32(data, a + 16)
                                attributes += Attribute(
                                    aNs, pool.getOrNull(aName) ?: return null, aName, aRaw, aType, aData
                                )
                            }
                            chunks += Chunk.Element(
                                pool.getOrNull(nameIdx) ?: return null, nameIdx, nsIdx, lineNumber, attributes
                            )
                        }
                        CHUNK_END_ELEMENT -> {
                            val lineNumber = u32(data, chunkStart + 8).toInt()
                            val nsIdx = u32(data, bodyStart).toInt()
                            val nameIdx = u32(data, bodyStart + 4).toInt()
                            chunks += Chunk.EndElement(nameIdx, nsIdx, lineNumber)
                        }
                        CHUNK_START_NAMESPACE, CHUNK_END_NAMESPACE -> {
                            val lineNumber = u32(data, chunkStart + 8).toInt()
                            val comment = u32(data, chunkStart + 12)
                            val nsIdx = u32(data, bodyStart).toInt()
                            val nameIdx = u32(data, bodyStart + 4).toInt()
                            chunks += Chunk.Namespace(type, nsIdx, nameIdx, lineNumber, comment)
                        }
                        else -> chunks += Chunk.Raw(data.copyOfRange(chunkStart, (chunkStart + chunkSize).toInt()))
                    }
                    pos += chunkSize.toInt()
                }

                val pool = strings ?: return null
                val packageName = chunks
                    .filterIsInstance<Chunk.Element>()
                    .firstOrNull { it.name == "manifest" }
                    ?.attributes
                    ?.firstOrNull { it.name == "package" && it.nsIdx == NO_NS }
                    ?.let { pool.getOrNull(it.rawValueIdx) }

                return ParsedFile(chunks, pool, resourceMap, packageName)
            }

            private fun parseStringPool(data: ByteArray, chunkStart: Int): List<String>? {
                // The pool's own header starts at chunkStart + 8: its declared
                // headerSize (28) already includes the 8-byte chunk header, so
                // the fields are at +8, not at +28.
                val bodyStart = chunkStart + 8
                if (bodyStart + 20 > data.size) return null
                val count = u32(data, bodyStart).toInt()
                val styleCount = u32(data, bodyStart + 4).toInt()
                val flags = u32(data, bodyStart + 8).toInt()
                val stringsStart = u32(data, bodyStart + 12).toInt()
                if (count < 0 || count > 200_000) return null
                // A manifest never carries styles; if one somehow does, refuse
                // rather than silently drop them on the way out.
                if (styleCount != 0) return null
                if (stringsStart < 0 || chunkStart + stringsStart > data.size) return null
                val utf8 = (flags and FLAG_UTF8) != 0
                if (bodyStart + 20L + count * 4L > data.size) return null
                val offsets = IntArray(count) { i -> u32(data, bodyStart + 20 + i * 4).toInt() }
                val poolBase = chunkStart + stringsStart
                val out = ArrayList<String>(count)
                for (i in 0 until count) {
                    val at = poolBase + offsets[i]
                    if (at < 0 || at >= data.size) return null
                    out += if (utf8) readUtf8(data, at) ?: return null else readUtf16(data, at) ?: return null
                }
                return out
            }

            private fun readUtf8(data: ByteArray, at: Int): String? {
                var p = at
                if (p >= data.size) return null
                // UTF-16 code-unit length prefix: not needed to read the bytes.
                p += if (data[p].toInt() and 0x80 != 0) 2 else 1
                if (p >= data.size) return null
                var len = data[p].toInt() and 0xFF
                if (len and 0x80 != 0) {
                    if (p + 1 >= data.size) return null
                    len = ((len and 0x7F) shl 8) or (data[p + 1].toInt() and 0xFF)
                    p += 2
                } else {
                    p += 1
                }
                if (len < 0 || p + len > data.size) return null
                return String(data, p, len, Charsets.UTF_8)
            }

            private fun readUtf16(data: ByteArray, at: Int): String? {
                var p = at
                if (p + 2 > data.size) return null
                var len = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                p += 2
                if (len and 0x8000 != 0) {
                    if (p + 2 > data.size) return null
                    len = ((len and 0x7FFF) shl 16) or
                        ((data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8))
                    p += 2
                }
                val bytes = len * 2L
                if (bytes < 0 || p + bytes > data.size) return null
                return String(data, p, bytes.toInt(), Charsets.UTF_16LE)
            }

            private fun u16(d: ByteArray, o: Int): Int =
                (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)

            private fun u32(d: ByteArray, o: Int): Long =
                (d[o].toLong() and 0xFF) or ((d[o + 1].toLong() and 0xFF) shl 8) or
                    ((d[o + 2].toLong() and 0xFF) shl 16) or ((d[o + 3].toLong() and 0xFF) shl 24)
        }
    }

    // ============================================================ byte helpers

    private fun put8(out: OutputStream, v: Int) { out.write(v and 0xFF) }

    private fun put16(out: OutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
    }

    private fun put32(out: OutputStream, v: Long) {
        out.write((v and 0xFF).toInt()); out.write(((v shr 8) and 0xFF).toInt())
        out.write(((v shr 16) and 0xFF).toInt()); out.write(((v shr 24) and 0xFF).toInt())
    }
}
