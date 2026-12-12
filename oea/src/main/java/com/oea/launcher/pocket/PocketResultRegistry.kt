package com.oea.launcher.pocket

/**
 * Process-local registry for external Activity results requested by Pocket.
 *
 * A host is identified by task + Activity class rather than an Activity object:
 * Android may recreate that object for a configuration change while the picker
 * is in front, and the result then arrives on the replacement instance. The
 * registry consequently never retains a destroyed Activity. All methods are
 * synchronized; app callbacks run outside the lock in PocketResultRouter.
 */
internal data class PocketResultHostKey(val taskId: Int, val activityName: String)

internal class PocketResultRegistry {
    data class Ticket(val host: PocketResultHostKey, val code: Int)
    data class Pending(
        val owner: Any,
        val callback: (Int, Any?) -> Unit
    )

    private var next = FIRST_CODE
    private val pending = LinkedHashMap<Ticket, Pending>()
    private val usedByHost = mutableMapOf<PocketResultHostKey, MutableSet<Int>>()

    @Synchronized
    fun register(
        host: PocketResultHostKey,
        owner: Any,
        callback: (Int, Any?) -> Unit
    ): Ticket {
        val used = usedByHost.getOrPut(host) { mutableSetOf() }
        repeat(CAPACITY) {
            val code = next
            next = if (next >= LAST_CODE) FIRST_CODE else next + 1
            if (used.add(code)) {
                val ticket = Ticket(host, code)
                pending[ticket] = Pending(owner, callback)
                return ticket
            }
        }
        throw IllegalStateException("Too many pending Pocket activity results")
    }

    /** Atomically claims a result so two host callbacks cannot deliver it twice. */
    @Synchronized
    fun take(host: PocketResultHostKey, code: Int): Pending? {
        if (code !in FIRST_CODE..LAST_CODE) return null
        val ticket = Ticket(host, code)
        val routed = pending.remove(ticket) ?: return null
        release(ticket)
        return routed
    }

    @Synchronized
    fun cancel(ticket: Ticket) {
        if (pending.remove(ticket) != null) release(ticket)
    }

    @Synchronized
    fun cancelOwner(owner: Any) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val (ticket, routed) = iterator.next()
            if (routed.owner !== owner) continue
            iterator.remove()
            release(ticket)
        }
    }

    private fun release(ticket: Ticket) {
        val used = usedByHost[ticket.host] ?: return
        used.remove(ticket.code)
        if (used.isEmpty()) usedByHost.remove(ticket.host)
    }

    companion object {
        const val FIRST_CODE = 0x5600
        const val LAST_CODE = 0x6FFF
        const val CAPACITY = LAST_CODE - FIRST_CODE + 1
    }
}
