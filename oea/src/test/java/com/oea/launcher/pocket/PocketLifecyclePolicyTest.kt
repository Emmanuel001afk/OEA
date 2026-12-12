package com.oea.launcher.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketLifecyclePolicyTest {
    @Suppress("unused", "UNUSED_PARAMETER")
    private class Signatures {
        fun stop(preserveWindow: Boolean, reason: String) = Unit
        fun restart(start: Boolean) = Unit
    }

    @Test
    fun attachStringAndBinderRolesDoNotDependOnAndroidVersionIndexes() {
        assertEquals("pocket:embedded", PocketLifecyclePolicy.stringArgument(0, "pocket:embedded", "com.app"))
        assertEquals("com.app", PocketLifecyclePolicy.stringArgument(1, "pocket:embedded", "com.app"))
        val token = Any()
        assertSame(token, PocketLifecyclePolicy.binderArgument(0, token))
        assertNull(PocketLifecyclePolicy.binderArgument(1, token))
        assertNull(PocketLifecyclePolicy.binderArgument(2, token))
    }

    @Test
    fun stopPreservesTheEmbeddedWindowAndRestartRequestsStart() {
        val stop = Signatures::class.java.getDeclaredMethod("stop", Boolean::class.javaPrimitiveType, String::class.java)
        assertEquals(
            listOf(true, "pocket:performStop"),
            PocketLifecyclePolicy.lifecycleArguments("performStop", stop)
        )
        val restart = Signatures::class.java.getDeclaredMethod("restart", Boolean::class.javaPrimitiveType)
        assertEquals(listOf(true), PocketLifecyclePolicy.lifecycleArguments("performRestart", restart))
        assertTrue(PocketLifecyclePolicy.lifecycleBoolean("performRestart"))
        assertTrue(PocketLifecyclePolicy.lifecycleBoolean("performStop"))
        assertFalse(PocketLifecyclePolicy.lifecycleBoolean("performResume"))
    }
}
