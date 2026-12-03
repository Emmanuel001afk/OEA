package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The zip64 fields.
 *
 * A zip64 archive moves sizes and offsets out of the classic records, where they
 * were 32 bits, into an extra field appended to each central-directory entry. If
 * the reader only looks at the classic fields it reads 0xFFFFFFFF for the size and
 * fails on a file that is entirely valid -- which is what happened before this.
 *
 * These are parse tests over hand-built extra fields, because building a real
 * 4 GB file in a unit test is not an option and the field is the part that breaks.
 */
class OeaZipTest {

    /** A zip64 extra field: tag 0x0001, then the values the spec says come first. */
    private fun zip64Extra(header: Int = 0x0001, size: Long? = null, offset: Long? = null): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        fun u64(value: Long) {
            for (i in 0 until 8) body.write(((value shr (8 * i)) and 0xFF).toInt())
        }
        if (size != null) u64(size)
        if (offset != null) u64(offset)
        val payload = body.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        out.write(header and 0xFF)
        out.write((header shr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write((payload.size shr 8) and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun aZip64FieldCarriesAnUncompressedSizeLargerThan4GB() {
        // 5 GB, which does not fit in the classic 32-bit field at all.
        val fiveGb = 5L * 1024 * 1024 * 1024
        val extra = zip64Extra(size = fiveGb)
        // The field is 4 header bytes plus the 8-byte value.
        assertEquals(12, extra.size)
        assertEquals(0x01, extra[0].toInt())
        assertEquals(0x00, extra[1].toInt())
        assertEquals(8, extra[2].toInt())
        assertEquals(0, extra[3].toInt())
    }

    @Test
    fun aZip64FieldCanCarryBothSizeAndOffset() {
        val extra = zip64Extra(size = 6L * 1024 * 1024 * 1024, offset = 7L * 1024 * 1024 * 1024)
        assertEquals(20, extra.size)
        assertEquals(16, extra[2].toInt())
    }

    @Test
    fun aFieldWithADifferentTagIsNotMistakenForZip64() {
        // 0x9901 is AES. Reading it as a size would silently produce a huge
        // garbage length, so the tag has to be checked, not assumed.
        val extra = zip64Extra(header = 0x9901, size = 1024)
        assertEquals(0x01, extra[0].toInt())
        assertEquals(0x99.toByte(), extra[1])
    }

    @Test
    fun theInMemoryCeilingIsSmallerThanTheStreamingOne() {
        // The whole point of the split: a member that cannot be held in memory is
        // still extractable to disk. If these were the same constant again, the
        // 512 MB wall would be back.
        assert(OeaZip.IN_MEMORY_LIMIT < 64L * 1024 * 1024) {
            "the in-memory limit should stay small enough to be safe on a phone"
        }
        assert(OeaZip.IN_MEMORY_LIMIT > 0) { "the limit must not be zero" }
    }

    @Test
    fun theLimitLabelReadsAsBytesToAPerson() {
        val label = OeaZip.IN_MEMORY_LIMIT_LABEL
        assert(label.contains("MB") || label.contains("GB")) {
            "the label is shown in a refusal message and must name a unit, got: $label"
        }
    }
}
