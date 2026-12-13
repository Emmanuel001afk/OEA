package com.oea.launcher.pocket

import android.os.IBinder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

internal data class PocketGuestDeathWitness(
    val pid: Int,
    val processName: String,
    val binder: IBinder
)

/** Home-owned live guest handles, also used before Pocket data reset/delete. */
internal object PocketGuestProcessRegistry {
    internal data class Handle(
        val sessionId: String,
        val recordId: String,
        val closeForReset: () -> PocketGuestDeathWitness?
    )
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

    /**
     * Main-thread only. Every live host must acknowledge its close request; an
     * exception fails the storage operation closed rather than becoming an
     * implicit "no guest" result. Duplicate same-process witnesses are removed.
     */
    fun closeRecordForReset(recordId: String): List<PocketGuestDeathWitness> {
        val witnesses = LinkedHashMap<Int, PocketGuestDeathWitness>()
        var failure: Throwable? = null
        handles[recordId]?.toList().orEmpty().forEach { handle ->
            try {
                handle.closeForReset()?.let { witness -> witnesses.putIfAbsent(witness.pid, witness) }
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
        }
        failure?.let { throw IllegalStateException("A live Pocket window could not be closed before erasing data", it) }
        return witnesses.values.toList()
    }

    fun isSlotLeased(slot: Int): Boolean = allocator.snapshot().any { it.slot == slot }

    fun quarantineSlot(slot: Int, nowMs: Long) = allocator.quarantine(slot, nowMs)

    fun activeCount(): Int = allocator.snapshot().size

    /** The PID a session's guest reported, so a dead slot can be told from a slow one. */
    fun noteGuestPid(sessionId: String, pid: Int) = allocator.noteGuestPid(sessionId, pid)

    /** True when that PID really was this session's guest and its slot is now retired. */
    fun guestProcessEnded(sessionId: String, pid: Int, nowMs: Long): Boolean =
        allocator.onGuestProcessEnded(sessionId, pid, nowMs)
}
