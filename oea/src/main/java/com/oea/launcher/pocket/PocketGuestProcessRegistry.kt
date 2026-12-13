package com.oea.launcher.pocket

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** Home-owned live guest handles, also used before Pocket data reset/delete. */
internal object PocketGuestProcessRegistry {
    internal data class Handle(val sessionId: String, val recordId: String, val closeForReset: () -> Unit)
    private val handles = ConcurrentHashMap<String, CopyOnWriteArraySet<Handle>>()
    private val allocator = PocketGuestSlotAllocator()

    fun acquire(sessionId: String, recordId: String, nowMs: Long): PocketGuestSlotAllocator.Lease? =
        allocator.acquire(sessionId, recordId, nowMs)

    fun register(recordId: String, handle: Handle) {
        handles.computeIfAbsent(recordId) { CopyOnWriteArraySet() } += handle
    }

    fun release(recordId: String, handle: Handle, nowMs: Long) {
        handles[recordId]?.let { set ->
            set -= handle
            if (set.isEmpty()) handles.remove(recordId, set)
        }
        allocator.release(handle.sessionId, nowMs)
    }

    fun closeRecordForReset(recordId: String) {
        handles[recordId]?.toList().orEmpty().forEach { handle -> runCatching { handle.closeForReset() } }
    }

    fun isSlotLeased(slot: Int): Boolean = allocator.snapshot().any { it.slot == slot }

    fun activeCount(): Int = allocator.snapshot().size
}
