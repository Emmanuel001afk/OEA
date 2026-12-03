package com.oea.launcher.miniapps

/**
 * Reads what an APK says about itself, without installing it.
 *
 * Why this exists
 * ---------------
 * Android's package installer is the only thing that may install an app, and that
 * does not change. But tapping a file and dropping straight into a system dialog
 * tells the user nothing: they see a package name, a wall of permission lines, and
 * a decision to make in three seconds.
 *
 * So OEA reads the package first, from the file, and shows what it found in the
 * same language the rest of the launcher uses: what the app calls itself, which
 * version, what it wants access to, and what it asks for that OEA would call
 * unusual. Then it hands the file to the installer, which still has the last word.
 *
 * That is a genuine improvement over the chooser, and it does not claim authority
 * OEA does not have.
 *
 * How the reading works
 * ---------------------
 * An APK is a zip, and [OeaZip] already reads zips. `AndroidManifest.xml` inside
 * it is not XML, though: it is Android's binary XML, a flat chunk format. This
 * decodes that format into elements, attributes and string values.
 *
 * What is deliberately missing: signature verification. Checking an APK's
 * signature means implementing APK Signature Scheme v2/v3 and X.509 parsing, and
 * Android does it properly at install time, with the system's own trust store. A
 * second implementation here would add a way to be wrong, not a way to be safe.
 * So this reports what the file says, and says so.
 */
internal object OeaApk {

    /** What the manifest claims about the app. */
    internal data class Summary(
        val packageName: String = "",
        val label: String = "",
        val versionName: String = "",
        val versionCode: Long = 0,
        val minSdk: Int = 0,
        val targetSdk: Int = 0,
        val permissions: List<String> = emptyList(),
        val features: List<String> = emptyList(),
        val isDebuggable: Boolean = false,
        val allowsBackup: Boolean = true,
        val error: String? = null
    ) {
        val isApk: Boolean get() = error == null
        /** Permissions that deserve a second look, with a plain reason for each. */
        fun warnings(): List<Pair<String, String>> = permissions.mapNotNull { permission ->
            val reason = when {
                permission.endsWith(".SEND_SMS") || permission.endsWith(".RECEIVE_SMS") ->
                    "can read and send your text messages"
                permission.endsWith(".READ_SMS") -> "can read your text messages"
                permission.endsWith(".CALL_PHONE") -> "can place calls without asking"
                permission.endsWith(".READ_CONTACTS") || permission.endsWith(".WRITE_CONTACTS") ->
                    "can read and change your contacts"
                permission.endsWith(".READ_CALL_LOG") -> "can read your call history"
                permission.endsWith(".ACCESS_FINE_LOCATION") -> "can track where you are"
                permission.endsWith(".RECORD_AUDIO") -> "can listen through the microphone"
                permission.endsWith(".CAMERA") -> "can use the camera"
                permission.endsWith(".MANAGE_EXTERNAL_STORAGE") -> "can read every file on the phone"
                permission.endsWith(".SYSTEM_ALERT_WINDOW") -> "can draw over other apps"
                permission.endsWith(".REQUEST_INSTALL_PACKAGES") -> "can install other apps"
                permission.endsWith(".BIND_ACCESSIBILITY_SERVICE") -> "can read everything on screen"
                permission.endsWith(".QUERY_ALL_PACKAGES") -> "can list every app you have"
                permission.startsWith("android.permission.") -> null
                else -> "declares a permission OEA does not recognise ($permission)"
            }
            reason?.let { permission to it }
        }
        /** True when nothing here is worth warning about. */
        val isUnremarkable: Boolean get() = warnings().isEmpty()
    }

    /**
     * Reads a manifest out of an APK's bytes.
     *
     * The caller has already unpacked `AndroidManifest.xml`; this does not touch
     * the zip itself, which keeps it pure and testable.
     */
    fun summary(manifest: ByteArray): Summary {
        val parsed = runCatching { BinaryXml.parse(manifest) }.getOrElse {
            return Summary(error = "this APK's manifest could not be read")
        }
        if (parsed.root == null) return Summary(error = "this APK's manifest is empty")

        val manifest = parsed.root
        val packageName = manifest.attribute("package")?.string.orEmpty()
        val versionName = manifest.attribute("versionName")?.string.orEmpty()
        val versionCode = manifest.attribute("versionCode")?.integer ?: 0L

        val usesSdk = manifest.child("uses-sdk")
        val minSdk = usesSdk?.attribute("minSdkVersion")?.integer?.toInt() ?: 1
        val targetSdk = usesSdk?.attribute("targetSdkVersion")?.integer?.toInt() ?: minSdk

        val application = manifest.child("application")
        val label = application?.attribute("label")?.string.orEmpty()
        val debuggable = application?.attribute("debuggable")?.boolean ?: false
        val backup = application?.attribute("allowBackup")?.boolean ?: true

        val permissions = manifest.children("uses-permission")
            .mapNotNull { it.attribute("name")?.string }
            .distinct()
            .sorted()
        val features = manifest.children("uses-feature")
            .mapNotNull { it.attribute("name")?.string }
            .distinct()
            .sorted()

        return Summary(
            packageName = packageName,
            label = label,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            permissions = permissions,
            features = features,
            isDebuggable = debuggable,
            allowsBackup = backup
        )
    }

    /**
     * The permissions a compiled manifest declares, for a caller that only wants
     * those.
     *
     * [summary] returns everything, which is right for the review screen and wrong
     * for the malware scanner: it looks at nine apps a second and only needs the
     * permission names. Reading the whole summary to throw most of it away would be
     * the same parse twice.
     */
    fun permissions(manifest: ByteArray): Set<String> = runCatching {
        val root = BinaryXml.parse(manifest).root ?: return emptySet()
        root.children("uses-permission").mapNotNull { it.attribute("name")?.string }.toSet()
    }.getOrDefault(emptySet())

    /** The package name a compiled manifest declares, or "" when unreadable. */
    fun packageName(manifest: ByteArray): String = runCatching {
        BinaryXml.parse(manifest).root?.attribute("package")?.string.orEmpty()
    }.getOrDefault("")

    /**
     * A label like `@string/app_name` is a resource reference, not text, and it
     * lives in `resources.arsc`, which is another whole format. Saying so is
     * better than showing the reference.
     */
    fun readableLabel(label: String, packageName: String): String = when {
        label.isBlank() -> packageName.ifBlank { "this app" }
        label.startsWith("@") -> packageName.ifBlank { "this app" }
        else -> label
    }

    // ------------------------------------------------------- Android binary XML

    /**
     * The chunked binary XML that `aapt` compiles `AndroidManifest.xml` into.
     *
     * Structure: a file header, then a string pool, then a stream of chunks. An
     * element chunk carries a name and a list of attributes; each attribute's name
     * and string value are indices into the pool. Integers (like versionCode) live
     * in the attribute's raw data rather than the pool, which is the detail that
     * makes every naive implementation show version 0.
     */
    private object BinaryXml {

        private const val CHUNK_STRING_POOL = 0x0001
        private const val CHUNK_RESOURCE_MAP = 0x0180
        private const val CHUNK_START_ELEMENT = 0x0102
        private const val CHUNK_END_ELEMENT = 0x0103
        private const val CHUNK_END_NAMESPACE = 0x0101

        // Attribute data types from Res_value.
        private const val TYPE_STRING = 0x03
        private const val TYPE_INT_DEC = 0x10
        private const val TYPE_INT_HEX = 0x11
        private const val TYPE_INT_BOOLEAN = 0x12
        private const val TYPE_REFERENCE = 0x01

        class Value(val string: String?, val integer: Long?, val bool: Boolean?) {
            val boolean: Boolean? get() = bool
        }

        class Attribute(val name: String, val value: Value)

        class Element(val name: String, val attributes: List<Attribute>) {
            val children = ArrayList<Element>()
            fun child(name: String): Element? = children.firstOrNull { it.name == name }
            fun children(name: String): List<Element> = children.filter { it.name == name }
            fun attribute(name: String): Value? = attributes.firstOrNull { it.name == name }?.value
        }

        class Parsed(val root: Element?)

        fun parse(data: ByteArray): Parsed {
            if (data.size < 8) return Parsed(null)
            val reader = Reader(data)
            reader.u16()                       // chunk type, 0x0003 for XML
            val headerSize = reader.u16()
            reader.u32()                       // file size
            reader.skip(headerSize - 8)

            var strings = ArrayList<String>()
            var resources = IntArray(0)
            var root: Element? = null
            val stack = ArrayList<Element>()

            while (reader.remaining() >= 8) {
                val type = reader.u16()
                val size = reader.u16()
                val chunkSize = reader.u32().toInt()
                val chunkStart = reader.pos
                if (chunkSize < 8 || chunkStart + chunkSize - 8 > data.size) break

                when (type) {
                    CHUNK_STRING_POOL -> strings = readStringPool(data, chunkStart)
                    CHUNK_RESOURCE_MAP -> {
                        val count = (chunkSize - 8) / 4
                        resources = IntArray(count) { reader.u32().toInt() }
                    }
                    CHUNK_START_ELEMENT -> {
                        reader.u32()               // line number
                        reader.u32()               // comment
                        reader.u32()               // namespace (unused)
                        val nameIndex = reader.u32().toInt()
                        val attributeStart = reader.u16()
                        val attributeSize = reader.u16()
                        val attributeCount = reader.u16()
                        reader.u16()               // id index
                        reader.u16()               // class index
                        reader.u16()               // style index

                        val name = strings.getOrElse(nameIndex) { "" }
                        val element = Element(name, emptyList())
                        val attributes = ArrayList<Attribute>()

                        reader.skip(attributeStart - 20)
                        repeat(attributeCount) {
                            val attributeStart = reader.pos
                            reader.u32()           // namespace
                            val attrNameIndex = reader.u32().toInt()
                            val rawValue = reader.u32().toInt()
                            reader.u16()           // value size
                            reader.u8()            // res0
                            val dataType = reader.u8()
                            val valueData = reader.u32().toInt()

                            val attrName = strings.getOrElse(attrNameIndex) { "" }
                            val value = when (dataType) {
                                TYPE_STRING -> Value(string = strings.getOrNull(valueData), integer = null, bool = null)
                                TYPE_INT_DEC, TYPE_INT_HEX -> Value(null, valueData.toLong() and 0xFFFFFFFFL, null)
                                TYPE_INT_BOOLEAN -> Value(null, null, valueData != 0)
                                TYPE_REFERENCE -> Value(
                                    string = if (rawValue >= 0) strings.getOrNull(rawValue) else null,
                                    integer = null, bool = null
                                )
                                else -> Value(string = strings.getOrNull(rawValue), integer = valueData.toLong(), bool = null)
                            }
                            if (attrName.isNotEmpty()) attributes += Attribute(attrName, value)
                            reader.seek(attributeStart + attributeSize)
                        }

                        val built = Element(name, attributes)
                        if (stack.isEmpty()) root = built else stack.last().children += built
                        stack += built
                    }
                    CHUNK_END_ELEMENT -> {
                        // The end element carries the same name; popping is enough.
                        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    }
                    CHUNK_END_NAMESPACE -> Unit
                }
                reader.seek(chunkStart + chunkSize - 8)
            }
            return Parsed(root)
        }

        private fun readStringPool(data: ByteArray, start: Int): ArrayList<String> {
            val reader = Reader(data, start)
            reader.u16()                       // type
            reader.u16()                       // header size
            val size = reader.u32().toInt()
            // ResStringPool_header, measured from here: stringCount, styleCount,
            // flags, stringsStart, stylesStart, then the offset array.
            val count = reader.u32().toInt()
            val styleCount = reader.u32().toInt()
            val flags = reader.u32()
            val stringsStart = reader.u32().toInt()
            reader.u32()                       // styles start

            val utf8 = flags and (1L shl 8) != 0L
            val offsets = IntArray(count) { reader.u32().toInt() }
            val pool = ArrayList<String>(count)
            val base = start + stringsStart
            for (index in 0 until count) {
                val at = base + offsets[index]
                if (at < 0 || at >= data.size) { pool += ""; continue }
                pool += if (utf8) readUtf8(data, at) else readUtf16(data, at)
            }
            // styleCount is unused, but reading it keeps the header honest.
            if (styleCount > 0) reader.u32()
            if (size <= 0) return ArrayList()
            return pool
        }

        /** UTF-8 in a string pool has a two-byte length prefix, in a varint form. */
        private fun readUtf8(data: ByteArray, at: Int): String {
            var p = at
            // UTF-16 length first, which is skipped.
            if (data[p].toInt() and 0x80 != 0) p += 2 else p += 1
            var length = data[p].toInt() and 0xFF
            if (length and 0x80 != 0) {
                length = ((length and 0x7F) shl 8) or (data[p + 1].toInt() and 0xFF)
                p += 2
            } else {
                p += 1
            }
            if (p + length > data.size) return ""
            return String(data, p, length, Charsets.UTF_8)
        }

        private fun readUtf16(data: ByteArray, at: Int): String {
            var p = at
            var length = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            p += 2
            if (length and 0x8000 != 0) {
                length = ((length and 0x7FFF) shl 16) or
                    (((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF))
                p += 2
            }
            val bytes = length * 2
            if (p + bytes > data.size) return ""
            return String(data, p, bytes, Charsets.UTF_16LE)
        }

        private class Reader(val data: ByteArray, var pos: Int = 0) {
            fun remaining() = data.size - pos
            fun u8(): Int { if (pos >= data.size) return 0; return data[pos++].toInt() and 0xFF }
            fun u16(): Int = u8() or (u8() shl 8)
            fun u32(): Long = (u16().toLong() and 0xFFFF) or ((u16().toLong() and 0xFFFF) shl 16)
            fun skip(count: Int) { pos = (pos + count).coerceIn(0, data.size) }
            fun seek(to: Int) { pos = to.coerceIn(0, data.size) }
        }
    }
}
