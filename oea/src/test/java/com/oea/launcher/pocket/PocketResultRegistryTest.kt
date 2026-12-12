package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketResultRegistryTest {
    private val host = PocketResultHostKey(42, "com.oea.launcher.hns.OeaHnsFloatHostActivity")

    @Test
    fun aRecreatedHostInstanceReceivesTheResultExactlyOnce() {
        val registry = PocketResultRegistry()
        val owner = Any()
        var delivered = 0
        val ticket = registry.register(host, owner) { code, _ ->
            if (code == 7) delivered++
        }
        assertTrue(ticket.code >= PocketResultRegistry.FIRST_CODE)

        // A replacement Activity has a new object identity but the same task/class key.
        val recreated = host.copy()
        assertNull(registry.take(host.copy(taskId = 43), ticket.code))
        val routed = registry.take(recreated, ticket.code)
        routed?.callback?.invoke(7, null)
        assertSame(owner, routed?.owner)
        assertEquals(1, delivered)
        assertNull(registry.take(recreated, ticket.code))
    }

    @Test
    fun closingOnePocketCancelsOnlyItsOwnRequests() {
        val registry = PocketResultRegistry()
        val first = Any()
        val second = Any()
        val cancelled = registry.register(host, first) { _, _ -> }
        val kept = registry.register(host, second) { _, _ -> }

        registry.cancelOwner(first)

        assertNull(registry.take(host, cancelled.code))
        assertSame(second, registry.take(host, kept.code)?.owner)
    }

    @Test
    fun ordinaryMiniAppRequestCodesAreNeverClaimed() {
        val registry = PocketResultRegistry()
        registry.register(host, Any()) { _, _ -> }
        assertNull(registry.take(host, 1001))
        assertNull(registry.take(host, PocketResultRegistry.LAST_CODE + 1))
    }

    @Test
    fun cancelledRequestCodesCanBeReusedAfterTheRangeWraps() {
        val registry = PocketResultRegistry()
        val owner = Any()
        val tickets = (0 until PocketResultRegistry.CAPACITY).map {
            registry.register(host, owner) { _, _ -> }
        }
        val refused = runCatching { registry.register(host, owner) { _, _ -> } }.exceptionOrNull()
        assertTrue("a full host range must fail honestly", refused is IllegalStateException)

        registry.cancel(tickets.first())
        val reused = registry.register(host, owner) { _, _ -> }
        assertEquals(PocketResultRegistry.FIRST_CODE, reused.code)
    }
}
