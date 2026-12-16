package com.oea.launcher.pocket

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Bounded hand-off; a timed-out task that has not started must never run later. */
internal fun <T> pocketMainThreadCall(
    isMainThread: Boolean,
    post: (Runnable) -> Boolean,
    timeoutMs: Long,
    block: () -> T
): T {
    if (isMainThread) return block()
    val task = FutureTask(block)
    check(post(task)) { "Pocket main thread rejected class loader initialization" }
    try {
        return task.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    } catch (error: TimeoutException) {
        task.cancel(false)
        throw TimeoutException("Pocket source class loader initialization timed out after ${timeoutMs}ms")
    } catch (error: InterruptedException) {
        task.cancel(false)
        Thread.currentThread().interrupt()
        throw error
    }
}
