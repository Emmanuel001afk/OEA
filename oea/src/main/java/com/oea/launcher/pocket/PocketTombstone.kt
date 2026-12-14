package com.oea.launcher.pocket

import com.google.protobuf.CodedInputStream
import java.io.InputStream

/** AOSP debuggerd/proto/tombstone.proto. Never export registers, memory or paths. */
internal object PocketTombstone {
    fun frames(stream: InputStream): List<String> {
        val input = CodedInputStream.newInstance(stream)
        input.setSizeLimit(8 * 1024 * 1024)
        var tid = -1
        var result = emptyList<String>()
        input.fields { tag ->
            when (tag) {
                6 * 8 -> tid = input.readUInt32()
                16 * 8 + 2 -> input.message {
                    var key = -2
                    val frames = mutableListOf<String>()
                    input.fields { field ->
                        when (field) {
                            8 -> key = input.readUInt32()
                            18 -> input.message {
                                input.fields { threadField ->
                                    if (threadField == 34 && frames.size < 8) {
                                        input.message { frames.add(frame(input)) }
                                    } else require(input.skipField(threadField))
                                }
                            }
                            else -> require(input.skipField(field))
                        }
                    }
                    if (key == tid) result = frames
                }
                else -> require(input.skipField(tag))
            }
            if (result.isNotEmpty()) return result
        }
        return result
    }

    private fun frame(input: CodedInputStream): String {
        var pc = 0L
        var file = "unknown"
        var symbol = ""
        input.fields { tag ->
            when (tag) {
                8 -> pc = input.readUInt64()
                34 -> symbol = input.readString().substringBefore('(').take(48)
                50 -> file = input.readString().substringAfterLast('/').take(64)
                else -> require(input.skipField(tag))
            }
        }
        return "$file+0x${pc.toString(16)} $symbol".trim().filter { it.code in 32..126 }
    }

    private inline fun CodedInputStream.fields(read: (Int) -> Unit) {
        while (true) {
            val tag = readTag()
            if (tag == 0) return
            read(tag)
        }
    }

    private inline fun CodedInputStream.message(read: () -> Unit) {
        val limit = pushLimit(readUInt32())
        read()
        popLimit(limit)
    }
}
