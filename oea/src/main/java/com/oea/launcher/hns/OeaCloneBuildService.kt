package com.oea.launcher.hns

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns ARSCLib/DEX heap use in `com.oea.launcher:clone`.
 *
 * Only files under OEA's app-private cache cross the process boundary; records,
 * diagnostics and install-session work return to Home's process. Thus a large
 * guest app cannot exhaust the same 128 MiB heap used by Home and live Pockets.
 */
class OeaCloneBuildService : Service() {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hns-clone-worker")
    }
    private val incoming = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == OeaCloneBuildProtocol.MSG_BUILD) accept(message)
        true
    })

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    private fun accept(message: Message) {
        val replyTo = message.replyTo ?: return
        val record = runCatching { OeaCloneBuildProtocol.record(message.data) }.getOrElse { error ->
            runCatching {
                replyTo.send(Message.obtain(null, OeaCloneBuildProtocol.MSG_FAILURE).apply {
                    data = OeaCloneBuildProtocol.failure(error)
                })
            }
            return
        }
        val workDir = runCatching {
            val root = File(File(applicationContext.cacheDir, "hns_clone_work"), record.id).canonicalFile
            File(root, "build-${UUID.randomUUID()}").canonicalFile.also { candidate ->
                require(candidate.parentFile == root && OeaCloneBuildProtocol.BUILD_DIRECTORY.matches(candidate.name)) {
                    "Invalid clone work directory"
                }
            }
        }.getOrElse { error ->
            runCatching {
                replyTo.send(Message.obtain(null, OeaCloneBuildProtocol.MSG_FAILURE).apply {
                    data = OeaCloneBuildProtocol.failure(error)
                })
            }
            return
        }
        executor.execute {
            var prepared: OeaHnsCloneInstall.Prepared? = null
            try {
                // A configuration change can bind a new Service instance while
                // an interrupted worker is finishing. Never hold two ARSCLib
                // graphs in this 128 MiB process, and never share their files.
                val built = synchronized(BUILD_LOCK) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Clone build cancelled")
                    OeaHnsCloneInstall.gather(applicationContext, record, workDir, budget())
                }
                prepared = built
                replyTo.send(Message.obtain(null, OeaCloneBuildProtocol.MSG_SUCCESS).apply {
                    data = OeaCloneBuildProtocol.success(built)
                })
            } catch (error: Throwable) {
                OeaApkCloner.cleanUp(workDir)
                runCatching { workDir.delete() }
                runCatching {
                    replyTo.send(Message.obtain(null, OeaCloneBuildProtocol.MSG_FAILURE).apply {
                        data = OeaCloneBuildProtocol.failure(error)
                    })
                }.onFailure { replyError ->
                    // If OOM left too little room even for the small failure
                    // parcel, let Binder/process death complete the client call.
                    error.addSuppressed(replyError)
                    android.util.Log.w("OeaCloneBuild", "Could not return clone build failure", error)
                }
            } finally {
                // A vanished caller cannot own the products; never leave large
                // signed APKs in cache after an install screen was closed.
                if (prepared != null && replyTo.binder.isBinderAlive.not()) {
                    prepared?.let { OeaHnsCloneInstall.discardProducts(it.products) }
                }
                System.gc()
            }
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** The heap THIS process was actually given, which largeHeap is meant to raise. */
    private fun budget(): OeaCloneMemoryBudget.Plan =
        OeaCloneMemoryBudget.plan(OeaCloneMemoryBudget.runtimeMaxBytes())

    companion object {
        private val BUILD_LOCK = Any()
    }
}

/** One-shot bound-service call with bind timeout, cancellation and process-death completion. */
internal object OeaCloneBuildClient {
    private const val BIND_TIMEOUT_MS = 15_000L

    interface Callback {
        fun onBuilt(prepared: OeaHnsCloneInstall.Prepared)
        fun onFailed(error: Throwable)
    }

    class Handle internal constructor(private val cancelAction: () -> Unit) {
        private val cancelled = AtomicBoolean(false)
        val isCancelled: Boolean get() = cancelled.get()
        fun cancel() {
            if (cancelled.compareAndSet(false, true)) cancelAction()
        }
    }

    fun build(context: Context, record: OeaHnsStore.CloneRecord, callback: Callback): Handle {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Clone build client starts on the main thread" }
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val settled = AtomicBoolean(false)
        var bindRequested = false
        lateinit var handle: Handle
        lateinit var bindTimeout: Runnable
        lateinit var connection: ServiceConnection

        fun unbind() {
            main.removeCallbacks(bindTimeout)
            if (bindRequested) {
                bindRequested = false
                runCatching { app.unbindService(connection) }
            }
        }

        fun finish(): Boolean {
            if (!settled.compareAndSet(false, true)) return false
            unbind()
            return true
        }

        val receiver = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (settled.get()) {
                if (message.what == OeaCloneBuildProtocol.MSG_SUCCESS) {
                    runCatching { OeaCloneBuildProtocol.success(app, record, message.data) }
                        .getOrNull()?.let { OeaHnsCloneInstall.discardProducts(it.products) }
                }
                return@Handler true
            }
            when (message.what) {
                OeaCloneBuildProtocol.MSG_SUCCESS -> {
                    val result = runCatching { OeaCloneBuildProtocol.success(app, record, message.data) }
                    if (finish()) result.fold(callback::onBuilt, callback::onFailed)
                    else result.getOrNull()?.let { OeaHnsCloneInstall.discardProducts(it.products) }
                }
                OeaCloneBuildProtocol.MSG_FAILURE -> {
                    val error = OeaCloneBuildProtocol.failureException(message.data)
                    if (finish()) callback.onFailed(error)
                }
            }
            true
        })

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (settled.get() || service == null) {
                    if (service != null && settled.get()) runCatching { app.unbindService(this) }
                    return
                }
                main.removeCallbacks(bindTimeout)
                try {
                    val request = Message.obtain(null, OeaCloneBuildProtocol.MSG_BUILD).apply {
                        data = OeaCloneBuildProtocol.request(record)
                        replyTo = receiver
                    }
                    Messenger(service).send(request)
                } catch (error: Throwable) {
                    if (finish()) callback.onFailed(error)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (finish()) callback.onFailed(
                    OeaCloneBuildException(
                        "The isolated clone builder stopped (Android reclaimed it or it ran out of memory). " +
                            "Home and your original app were not stopped; retry the build."
                    )
                )
            }

            override fun onBindingDied(name: ComponentName?) {
                if (finish()) callback.onFailed(
                    OeaCloneBuildException("Android ended the isolated clone builder connection. Retry the build.")
                )
            }

            override fun onNullBinding(name: ComponentName?) {
                if (finish()) callback.onFailed(
                    OeaCloneBuildException("The isolated clone builder did not expose its build interface.")
                )
            }
        }

        bindTimeout = Runnable {
            if (finish()) callback.onFailed(
                OeaCloneBuildException("Android did not start the isolated clone builder within 15 seconds.")
            )
        }

        handle = Handle {
            if (finish()) Unit
        }
        var bindError: Throwable? = null
        bindRequested = try {
            app.bindService(
                Intent(app, OeaCloneBuildService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        } catch (error: Throwable) {
            bindError = error
            false
        }
        if (bindRequested) {
            main.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
        } else if (settled.compareAndSet(false, true)) {
            callback.onFailed(
                bindError ?: OeaCloneBuildException(
                    "Android refused to start the isolated clone builder. Retry the build."
                )
            )
        }
        return handle
    }
}
