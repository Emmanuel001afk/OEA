package com.oea.launcher.pocket

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Bridges genuinely external startActivityForResult calls through OEA's real
 * host Activity, then returns the result to the owning Pocket stack. Codes are
 * allocated in a high range so OEA's own mini-app pickers do not collide.
 */
internal object PocketResultRouter {
    private val registry = PocketResultRegistry()

    fun launch(
        owner: Any,
        host: Activity?,
        intent: Intent,
        options: Bundle?,
        callback: (Int, Intent?) -> Unit
    ): Boolean {
        if (host == null || host.isFinishing || host.isDestroyed) return false
        val ticket = registry.register(host.key(), owner) { code, payload ->
            callback(code, payload as? Intent)
        }
        return try {
            host.startActivityForResult(Intent(intent), ticket.code, options)
            true
        } catch (error: Throwable) {
            registry.cancel(ticket)
            throw error
        }
    }

    /** Returns true when this result belonged to a Pocket caller. */
    fun dispatch(host: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val routed = registry.take(host.key(), requestCode) ?: return false
        runCatching { routed.callback(resultCode, data) }
        return true
    }

    fun cancelOwner(owner: Any) = registry.cancelOwner(owner)

    private fun Activity.key() = PocketResultHostKey(taskId, javaClass.name)
}
