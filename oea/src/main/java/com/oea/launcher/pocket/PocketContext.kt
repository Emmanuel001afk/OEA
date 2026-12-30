package com.oea.launcher.pocket

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Handler
import android.view.Display
import android.view.LayoutInflater
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The app-facing identity and storage boundary for one Pocket window.
 *
 * Resources, package name, class loader and ApplicationInfo answer as the
 * source app; files, databases and preferences are redirected to this Pocket's
 * own directories. System services still come from Android through OEA.
 * Explicit intents into the source package are offered to the in-process
 * activity stack first, so a login/settings screen does not jump out into the
 * phone's original app and account.
 */
internal class PocketContext(
    base: Context,
    hostAppContext: Context,
    private val environment: PocketEnvironment,
    private val routingOverride: PocketEnvironment.Routing? = null,
    private val deviceProtected: Boolean = false,
    private val resourceOverride: Resources? = null
) : ContextWrapper(base) {

    private val host = hostAppContext.applicationContext
    private var inflater: LayoutInflater? = null
    private val storageRoot: File
        get() = if (deviceProtected) File(environment.identity.dataDir, "device_protected")
        else environment.identity.dataDir
    private val files by lazy { ensure(File(storageRoot, "files")) }
    private val databases by lazy { ensure(File(storageRoot, "databases")) }
    private val noBackup by lazy { ensure(File(storageRoot, "no_backup")) }
    private val codeCache by lazy { ensure(File(storageRoot, "code_cache")) }
    private val externalFiles by lazy { ensure(File(storageRoot, "external/files")) }
    private val externalCache by lazy { ensure(File(storageRoot, "external/cache")) }
    private val externalMedia by lazy { ensure(File(storageRoot, "external/media")) }
    private val obb by lazy { ensure(File(storageRoot, "obb")) }

    override fun getResources(): Resources = resourceOverride ?: environment.pocketResources

    override fun getAssets(): AssetManager = environment.pocketResources.assets

    override fun getClassLoader(): ClassLoader = environment.loader

    override fun getPackageName(): String = environment.packageName

    // AppOps checks this against the real Linux UID. Claiming the foreign
    // package here makes framework services throw SecurityException even
    // though getPackageName() must still answer as the virtual app.
    override fun getOpPackageName(): String = host.opPackageName

    override fun getPackageCodePath(): String = environment.sourceContext.packageCodePath

    override fun getPackageResourcePath(): String = environment.sourceContext.packageResourcePath

    override fun getApplicationInfo(): ApplicationInfo = environment.applicationInfo

    /**
     * Keep the source ContextImpl's ApplicationPackageManager, not OEA's host
     * one. Explicit package/certificate queries therefore return the original
     * installed APK's signing identity, including GET_SIGNING_CERTIFICATES.
     *
     * The instance's binder is shimmed once by [PocketPackageManagerPolicy]
     * to answer UID-identity rejections on three methods (Gemini's
     * setComponentEnabledSetting, SAI's canRequestPackageInstalls): the guest
     * runs as OEA's UID, so the system refuses calls the app's own identity
     * would pass — rejections the app cannot catch around a framework call.
     * No identity is rewritten; every other call reaches the real service.
     *
     * Deliberately do not proxy ApplicationPackageManager.mPM to rewrite a
     * self ApplicationInfo's dataDir: since API 31, getApplicationInfo reads
     * PackageManager's process-wide static cache, whose recompute calls
     * ActivityThread.getPackageManager() and bypasses the instance mPM.
     * Hooking that global service/cache would leak one Pocket's paths into
     * OEA, the original app and other Pockets. A PackageManager facade needs
     * 179 abstract delegates on API 36 and is equally brittle. Consequently
     * context.applicationInfo/dataDir are isolated, while a direct self
     * packageManager.getApplicationInfo query retains the source dataDir.
     */
    override fun getPackageManager(): PackageManager = environment.sourceContext.packageManager

    override fun getApplicationContext(): Context = environment.application ?: host

    /**
     * The isolated session's base context is an OEA-owned WindowContext
     * (display/configuration state for the SurfaceControlViewHost), so the
     * inherited registerReceiver would anchor receivers to OEA's ContextImpl:
     * Device Info's BATTERY_CHANGED receiver then resolved a guest string
     * against OEA's resources and died with Resources$NotFoundException
     * (log 2026-12-21). Register against the source package's ContextImpl
     * instead — onReceive receives the guest's own resources, and
     * unregisterReceiver takes the same route so the dispatchers match.
     */
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
        environment.sourceContext.registerReceiver(receiver, filter)

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter,
        broadcastPermission: String?,
        scheduler: Handler?
    ): Intent? = environment.sourceContext.registerReceiver(receiver, filter, broadcastPermission, scheduler)

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter,
        broadcastPermission: String?,
        scheduler: Handler?,
        flags: Int
    ): Intent? = environment.sourceContext.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter,
        flags: Int
    ): Intent? = environment.sourceContext.registerReceiver(receiver, filter, flags)

    override fun unregisterReceiver(receiver: BroadcastReceiver) {
        environment.sourceContext.unregisterReceiver(receiver)
    }

    /**
     * Component callbacks must not walk down to the raw ContextImpl under
     * this wrapper: a guest process never registers an application with
     * ActivityThread, so the framework default (`Context.register…` →
     * `getApplicationContext()`) finds null and throws — Jumia and DeepSeek
     * both died this way inside Compose's `startObserving`, two wrappers
     * above the crash. Register on the host application instead: same
     * process, so delivery of trim/config callbacks is identical, and its
     * chain is the one Android really bootstrapped.
     */
    override fun registerComponentCallbacks(callback: ComponentCallbacks) {
        host.registerComponentCallbacks(callback)
    }

    override fun unregisterComponentCallbacks(callback: ComponentCallbacks) {
        host.unregisterComponentCallbacks(callback)
    }

    override fun getSystemService(name: String): Any? =
        if (name == LAYOUT_INFLATER_SERVICE) {
            inflater ?: LayoutInflater.from(baseContext)
                .cloneInContext(this)
                .also { inflater = it }
        } else {
            super.getSystemService(name)
        }

    override fun createPackageContext(packageName: String, flags: Int): Context =
        when {
            packageName == environment.packageName -> this
            // GMS code (Dynamite modules, its resources) must not load into a
            // guest: everything it then calls is identity-checked against
            // OEA's UID and rejected, which kills the window before the app
            // shows. Present the same absence a no-GMS phone presents.
            PocketGmsGate.isGmsPackage(packageName) ->
                throw android.content.pm.PackageManager.NameNotFoundException(packageName)
            else -> super.createPackageContext(packageName, flags)
        }

    /**
     * Refuse GMS service binds for this guest. Every GMS IPC requires a
     * bound connection first, so this single door keeps identity-checked
     * calls from ever being placed; SDKs receive the ordinary "service
     * unavailable" answer their no-GMS paths are built on. OEA's own
     * contexts are not wrapped and keep full Play services.
     */
    override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
        val resolved = runCatching {
            packageManager.resolveService(service, PackageManager.MATCH_DEFAULT_ONLY)
                ?.serviceInfo?.packageName
        }.getOrNull()
        if (PocketGmsGate.isGmsService(service.component?.packageName, service.`package`, resolved)) {
            android.util.Log.i(
                "PocketGmsGate",
                "Refused Google Play services bind for ${environment.packageName}: " +
                    "a Pocket guest has no GMS identity, so SDKs take their no-GMS path."
            )
            return false
        }
        return super.bindService(service, conn, flags)
    }

    // ------------------------------------------------------------ preferences

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        environment.sharedPreferences(name, mode, deviceProtected)

    // Hidden framework overload used reflectively by some support libraries;
    // like Instrumentation's hooks, it is absent from the public SDK stub.
    @Suppress("VIRTUAL_MEMBER_HIDDEN")
    fun getSharedPreferences(file: File, mode: Int): SharedPreferences =
        environment.sharedPreferences(
            PocketStoragePolicy.preferenceKey(storageRoot, file), mode, deviceProtected
        )

    // --------------------------------------------------------------- files

    override fun getFilesDir(): File = files

    override fun getCacheDir(): File = ensure(if (deviceProtected) File(storageRoot, "cache") else environment.identity.cacheDir)

    override fun getCodeCacheDir(): File = codeCache

    override fun getNoBackupFilesDir(): File = noBackup

    override fun getDataDir(): File = ensure(storageRoot)

    override fun getDir(name: String, mode: Int): File =
        ensure(child(storageRoot, "app_$name"))

    override fun getFileStreamPath(name: String): File = child(files, name)

    override fun openFileOutput(name: String, mode: Int): FileOutputStream {
        val file = child(files, name)
        file.parentFile?.mkdirs()
        return FileOutputStream(file, mode and MODE_APPEND != 0)
    }

    override fun openFileInput(name: String): FileInputStream =
        FileInputStream(child(files, name))

    override fun deleteFile(name: String): Boolean = child(files, name).delete()

    override fun fileList(): Array<String> = files.list() ?: emptyArray()

    override fun getExternalFilesDir(type: String?): File =
        ensure(if (type.isNullOrEmpty()) externalFiles else child(externalFiles, type))

    override fun getExternalFilesDirs(type: String?): Array<File> =
        arrayOf(getExternalFilesDir(type))

    override fun getExternalCacheDir(): File = externalCache

    override fun getExternalCacheDirs(): Array<File> = arrayOf(externalCache)

    override fun getExternalMediaDirs(): Array<File> = arrayOf(externalMedia)

    override fun getObbDir(): File = obb

    override fun getObbDirs(): Array<File> = arrayOf(obb)

    // ------------------------------------------------------------ databases

    override fun getDatabasePath(name: String): File = child(databases, name)

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?
    ): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?
    ): SQLiteDatabase {
        if (name == ":memory:") return SQLiteDatabase.create(factory)
        val file = getDatabasePath(name)
        file.parentFile?.mkdirs()
        val db = if (errorHandler == null) {
            SQLiteDatabase.openOrCreateDatabase(file, factory)
        } else {
            SQLiteDatabase.openOrCreateDatabase(file.absolutePath, factory, errorHandler)
        }
        if (mode and MODE_ENABLE_WRITE_AHEAD_LOGGING != 0) {
            db.enableWriteAheadLogging()
        }
        return db
    }

    override fun deleteDatabase(name: String): Boolean =
        SQLiteDatabase.deleteDatabase(getDatabasePath(name))

    override fun databaseList(): Array<String> =
        databases.list { _, name -> PocketStoragePolicy.isDatabaseMainFile(name) } ?: emptyArray()

    override fun moveDatabaseFrom(sourceContext: Context, name: String): Boolean {
        val source = sourceContext.getDatabasePath(name)
        if (!source.isFile) return false
        val target = getDatabasePath(name)
        target.parentFile?.mkdirs()
        source.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return sourceContext.deleteDatabase(name)
    }

    // ------------------------------------------------------------ navigation

    override fun startActivity(intent: Intent) = startActivity(intent, null)

    override fun startActivity(intent: Intent, options: Bundle?) {
        val routing = routingOverride ?: environment.activeRouting
        try {
            val router = routing?.route
            if (router != null) {
                if (router(intent, options)) return
            } else if (!mayForwardExternalIntent(
                environment.packageName,
                intent,
                resolvePocketIntent(environment.sourceContext.packageManager, intent)
            )) {
                // A surviving Application thread after the last window closed
                // has no owner stack. Absence of a router is never permission
                // to launch the original package under OEA's UID. This includes
                // source-only, mixed, and failed implicit Intent resolutions.
                android.util.Log.w("PocketContext", "Consumed unrouted Pocket self-intent after teardown")
                return
            }
            val external = routing?.external
            if (external != null) {
                external(Intent(intent), options)
                return
            }
            val launchContext = baseContext as? Activity ?: host
            val outgoing = Intent(intent).apply {
                if (launchContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchContext is Activity) launchContext.startActivity(outgoing, options)
            else launchContext.startActivity(outgoing)
        } catch (error: Throwable) {
            val unwrapped = unwrap(error)
            val fault = routing?.fault
            if (fault != null) fault(Stage.NAVIGATE, unwrapped)
            else android.util.Log.w("PocketContext", "Contained navigation after Pocket teardown", unwrapped)
        }
    }

    override fun startActivities(intents: Array<Intent>) = startActivities(intents, null)

    override fun startActivities(intents: Array<Intent>, options: Bundle?) {
        intents.forEach { startActivity(it, options) }
    }

    // AndroidX/AppCompat creates derived contexts for configuration, locale
    // and display changes. Re-wrap every one: returning ContextImpl here would
    // silently restore OEA's package, resources and storage halfway through
    // view inflation.
    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        val copy = Configuration(overrideConfiguration)
        return wrap(
            baseContext.createConfigurationContext(copy),
            resources = environment.resourcesFor(copy)
        )
    }

    override fun createDisplayContext(display: Display): Context {
        val derived = baseContext.createDisplayContext(display)
        val sourceResources = runCatching {
            environment.sourceContext.createDisplayContext(display).resources
        }.getOrElse {
            Resources(
                environment.pocketResources.assets,
                derived.resources.displayMetrics,
                Configuration(derived.resources.configuration)
            )
        }
        return wrap(derived, resources = sourceResources)
    }

    override fun createDeviceProtectedStorageContext(): Context =
        wrap(baseContext.createDeviceProtectedStorageContext(), deviceProtected = true)

    override fun createContextForSplit(splitName: String): Context {
        val knownSplits = environment.applicationInfo.splitNames?.toSet().orEmpty()
        if (splitName.isBlank() || splitName in knownSplits) return this
        val split = environment.sourceContext.createContextForSplit(splitName)
        return wrap(split, resources = split.resources)
    }

    private fun wrap(
        base: Context,
        deviceProtected: Boolean = this.deviceProtected,
        resources: Resources? = resourceOverride
    ): PocketContext = PocketContext(base, host, environment, routingOverride, deviceProtected, resources)

    private fun ensure(file: File): File = file.apply { mkdirs() }

    private fun child(root: File, name: String): File = PocketStoragePolicy.child(root, name)
}
