package com.oea.launcher.hns

import android.app.Activity
import android.os.Bundle
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.pocket.PocketResultRouter

/**
 * A real Activity for OEA's floating windows to build their Views in.
 *
 * OEA's own apps are Views, and a View needs an Activity: the builders take one, they
 * ask it for permissions, they start pickers through it, and `miniIndexBack()` is
 * defined on it. A floating window drawn from a Service has none of those, which is
 * why the overlay path used to build *stand-ins* — a smaller calculator, a quick note
 * pad — that looked like the app and were not the app. That is the same lie as a
 * browser standing in for WhatsApp, just a subtler one.
 *
 * This activity is that Activity. It is transparent, draws nothing itself, and stays
 * out of Recents; its only job is to exist while a floating window needs a host. The
 * window still belongs to the overlay — this is the context the app's View is built
 * in, not something the user sees or navigates to.
 */
class OeaHnsFloatHostActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // It is a host, not a screen. Left focusable it took focus from whatever was
        // in front of it, and left in Recents it appeared as an "OEA Floating Window"
        // entry with nothing in it. It is never the visible app UI itself — the
        // overlay owns that surface — so this
        // host gives Pocket Activities and OEA Views a real Activity owner.
        runCatching {
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            )
        }
        OeaFaultShield.guard("hns:float-host:create") {
            cancelHostDeadline()
            instance = this
            val waiting = pending
            pending = null
            pendingFailure = null
            if (waiting == null && OeaHnsFloatManager.count() == 0) {
                // A host that arrived after its startup deadline has no owner.
                finish()
                return@guard
            }
            waiting?.invoke(this)
        }
    }

    override fun onPause() {
        // A picker, another task, Home or the shade taking over must never leave
        // a focusable overlay above the app that now owns the screen.
        OeaHnsFloatManager.onHostTaskFocusLost()
        super.onPause()
    }

    override fun onStop() {
        OeaHnsFloatManager.onHostTaskFocusLost()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        OeaHnsFloatManager.onConfigurationChanged(newConfig)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (PocketResultRouter.dispatch(this, requestCode, resultCode, data)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        if (isChangingConfigurations) {
            OeaHnsFloatManager.onConfigurationChanged(resources.configuration)
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var instance: OeaHnsFloatHostActivity? = null

        /** The one caller waiting for the host to come up, and how to say it could not. */
        @Volatile private var pending: ((Activity) -> Unit)? = null
        @Volatile private var pendingFailure: (() -> Unit)? = null
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private var hostDeadline: Runnable? = null
        private var hostGeneration = 0L
        private const val HOST_START_TIMEOUT_MS = 5_000L

        private fun cancelHostDeadline() {
            hostDeadline?.let(main::removeCallbacks)
            hostDeadline = null
            hostGeneration++
        }

        /** True when a host Activity is alive and usable right now. */
        fun alive(): Boolean = instance?.let { !it.isFinishing && !it.isDestroyed } == true

        /**
         * Lets the host go once no floating window needs it.
         *
         * It exists only to give OEA's apps an Activity to build in. Left alive, it
         * is a transparent activity holding a task for as long as OEA runs.
         */
        fun hasPending(): Boolean = pending != null

        fun release() {
            val interrupted = pendingFailure
            cancelHostDeadline()
            instance?.let { activity -> runCatching { activity.finish() } }
            instance = null
            pending = null
            pendingFailure = null
            interrupted?.let { failure ->
                runCatching(failure).onFailure { OeaFaultShield.note("hns.float-host.release", it) }
            }
        }

        /** Runs after the current waiter chain; successful mounts make this a no-op. */
        fun releaseIfUnused() {
            main.post {
                if (pending == null && OeaHnsFloatManager.count() == 0) release()
            }
        }

        /**
         * The live host, for a caller that is already inside a mount and cannot wait.
         *
         * Returns null when there is none: the caller then shows its own honest
         * fallback rather than a stand-in for the app.
         */
        fun companionActivity(): Activity? =
            instance?.takeIf { !it.isFinishing && !it.isDestroyed }

        /**
         * Runs [then] with a usable Activity, starting one if there is none.
         *
         * Only one caller can wait: floating two apps at once would otherwise race for
         * the same callback. The second call sees [instance] already set and runs
         * immediately.
         */
        fun obtain(
            context: android.content.Context,
            then: (Activity) -> Unit,
            onUnavailable: () -> Unit = {}
        ) {
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                main.post { obtain(context, then, onUnavailable) }
                return
            }
            instance?.let { activity ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    then(activity)
                    return
                }
                instance = null
            }
            if (pending != null) {
                // Someone is already bringing a host up; wait for the same one.
                // One consumer's UI failure must not strand the other waiters.
                val previous = pending
                val previousFailure = pendingFailure
                pending = { activity ->
                    previous?.let { waiter ->
                        runCatching { waiter(activity) }.onFailure { OeaFaultShield.note("hns.float-host.waiter", it) }
                    }
                    then(activity)
                }
                pendingFailure = {
                    previousFailure?.let { failure ->
                        runCatching(failure).onFailure { OeaFaultShield.note("hns.float-host.failure", it) }
                    }
                    onUnavailable()
                }
                return
            }
            pending = then
            pendingFailure = onUnavailable
            val generation = ++hostGeneration
            hostDeadline = Runnable {
                if (generation != hostGeneration || alive()) return@Runnable
                hostDeadline = null
                val failure = pendingFailure
                pending = null
                pendingFailure = null
                OeaFaultShield.note(
                    "hns.float-host",
                    IllegalStateException("Floating window host did not start within 5 seconds")
                )
                failure?.let { callback ->
                    runCatching(callback).onFailure { OeaFaultShield.note("hns.float-host.timeout", it) }
                }
            }.also { main.postDelayed(it, HOST_START_TIMEOUT_MS) }
            runCatching {
                context.startActivity(
                    android.content.Intent(context.applicationContext, OeaHnsFloatHostActivity::class.java)
                        .addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                        )
                )
            }.onFailure {
                if (generation != hostGeneration) return@onFailure
                cancelHostDeadline()
                pending = null
                pendingFailure = null
                OeaFaultShield.note("hns.float-host", it)
                runCatching(onUnavailable).onFailure { OeaFaultShield.note("hns.float-host.refused", it) }
            }
        }
    }
}
