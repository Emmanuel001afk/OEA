package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Test

class PocketTombstoneTest {
    @Test fun selectsFaultingThreadAndRemovesDirectory() {
        fun thread(id: Byte) = byteArrayOf(-126, 1, 15, 8, id, 18, 11, 34, 9, 8, 42, 50, 5) +
            "/$id.so".toByteArray()
        val trace = byteArrayOf(48, 2) + thread(1) + thread(2)
        assertEquals(listOf("2.so+0x2a"), PocketTombstone.frames(trace.inputStream()))
    }
}
