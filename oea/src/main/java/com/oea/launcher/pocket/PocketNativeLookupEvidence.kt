package com.oea.launcher.pocket

import java.util.concurrent.ConcurrentHashMap

/** Bounded observations, not claims that a library was loaded or registered. */
internal object PocketNativeLookupEvidence {
    private const val MAX_LOOKUPS = 5
    private const val MAX_RECORDS = 8
    private class Record(var environment: String) {
        val lookups = ArrayDeque<String>()
    }
    private val records = ConcurrentHashMap<String, Record>()

    fun start(id: String, environment: String) {
        if (records.size >= MAX_RECORDS && !records.containsKey(id)) return
        records[id] = Record(environment.take(300))
    }

    fun lookup(id: String, name: String, source: String) {
        val record = records[id] ?: return
        // Library names should be simple identifiers; never persist arbitrary paths or text.
        val safeName = if (name.length in 1..50 && name.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }) name else "<redacted>"
        val safeSource = when (source) {
            "pocket-path", "source-path", "not-found", "lookup-error" -> source
            else -> "unknown"
        }
        synchronized(record) {
            if (record.lookups.size == MAX_LOOKUPS) record.lookups.removeFirst()
            record.lookups.addLast("$safeName=$safeSource")
        }
    }

    fun lines(id: String): List<String> {
        val record = records[id] ?: return listOf("Native evidence: unavailable (loader not initialized or process died)")
        return synchronized(record) {
            listOf(
                "Native environment: ${record.environment}",
                "Native lookup only; this does not prove loading or JNI registration. " +
                    if (record.lookups.isEmpty()) "No Pocket loader lookup observed." else "Recent: ${record.lookups.joinToString(", ")}"
            )
        }
    }

    fun clear(id: String) { records.remove(id) }
}
