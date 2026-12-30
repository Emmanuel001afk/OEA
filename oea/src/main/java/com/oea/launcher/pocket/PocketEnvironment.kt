package com.oea.launcher.pocket

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.os.Looper
import android.os.Handler
import android.util.DisplayMetrics
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ConcurrentHashMap

/** Runs an app callback with the same thread-context loader Android would supply. */
internal inline fun <T> withPocketLoader(loader: ClassLoader, block: () -> T): T {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    thread.contextClassLoader = loader
    return try {
        block()
    } finally {
        thread.contextClassLoader = previous
    }
}

/**
 * Process-wide Application/loader/provider state shared by every window of ONE
 * Pocket record. Each ActivityStack owns its window Resources and publishes an
 * atomic Routing snapshot; closing the newest restores the surviving window.
 *
 * Android already has the installed source APK's verified package table,
 * split-aware resources and native-library layout. `createPackageContext`
 * lets us reuse those public facilities instead of reflecting AssetManager on
 * modern Android. Dex still uses [PocketRuntime]'s per-Pocket app-first loader
 * so libraries and statics belong to this instance, not to OEA.
 *
 * The app's real [Application] is constructed and started once, on the main
 * thread, against sandboxed [PocketContext] storage. Activities in a float,
 * full-screen host or split pane therefore see the app's Application class and
 * the same persisted account rather than an accidental OEA Application cast.
 */
internal class PocketEnvironment private constructor(
    val recordId: String,
    val packageName: String,
    val sourceContext: Context,
    private val hostAppContext: Context,
    val identity: PocketIdentity,
    val loader: ClassLoader,
    val pocketResources: Resources,
    val applicationInfo: ApplicationInfo,
    private val startupProviders: List<ProviderInfo>
) {
    @Volatile
    var application: Application? = null
        private set

    internal data class Routing(
        val route: (Intent, Bundle?) -> Boolean,
        val external: (Intent, Bundle?) -> Unit,
        val fault: (Stage, Throwable) -> Unit
    )

    /** One atomic snapshot for Application/Context calls during window hand-off. */
    @Volatile
    internal var activeRouting: Routing? = null
        private set
    private val routings = PocketLatestRouter<Routing>()

    @Synchronized
    fun installRouting(routing: Routing) {
        routings.install(routing)
        publishRouting()
    }

    @Synchronized
    fun uninstallRouting(routing: Routing) {
        routings.uninstall(routing)
        publishRouting()
    }

    private fun publishRouting() {
        activeRouting = routings.current()
    }

    private val preferenceStores = ConcurrentHashMap.newKeySet<Pair<String, Boolean>>()
    private val liveProviders = ArrayList<ContentProvider>()
    private val componentFactory: Any? by lazy { createComponentFactory() }

    /** Main-thread only: returns the one Application for this Pocket. */
    fun requireApplication(): Application {
        application?.let { return it }
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Pocket Application must be created on Android's main thread"
        }
        return synchronized(this) {
            application?.let { return it }
            val className = applicationInfo.className
                ?.takeIf { it.isNotBlank() }
                ?: applicationInfo.name?.takeIf { it.isNotBlank() }
                ?: "android.app.Application"
            val created = instantiateApplication(className)
            // Publish before attach: attachBaseContext/onCreate may legitimately
            // ask the context for its Application.
            application = created
            publishSourceApplication(created)
            try {
                val appContext = PocketContext(sourceContext, hostAppContext, this)
                withPocketLoader(loader) {
                    val attach = PocketFrameworkAccess.declaredMethods(Application::class.java)
                        .first { it.name == "attach" && it.parameterTypes.contentEquals(arrayOf(Context::class.java)) }
                        .apply { isAccessible = true }
                    invokeReflectively(attach, created, appContext)
                    // Answer UID-identity rejections on the three PackageManager
                    // methods the system refuses under OEA's UID (Gemini,
                    // SAI) before any guest code — providers included — runs.
                    // The getter keeps handing out the source ContextImpl's
                    // real ApplicationPackageManager; only its binder is shimmed.
                    PocketPackageManagerPolicy.wrapIdentityRejections(sourceContext.packageManager)
                    // Android's handleBindApplication installs main-process
                    // providers after Application.attach and BEFORE onCreate.
                    // FirebaseInitProvider and AndroidX Startup depend on this.
                    installStartupProviders(appContext)
                    created.onCreate()
                }
                created
            } catch (error: Throwable) {
                application = null
                shutdownProviders()
                throw unwrap(error)
            }
        }
    }

    /** Resolves DEX metadata off main without running guest static initialisers. */
    fun prepareProvidersOffMain() {
        val appClass = applicationInfo.className?.takeIf { it.isNotBlank() }
            ?: applicationInfo.name?.takeIf { it.isNotBlank() }
        if (appClass != null && appClass != "android.app.Application") {
            Class.forName(appClass, false, loader)
        }
        startupProviders.forEach { info ->
            Class.forName(PocketComponentPolicy.className(packageName, info.name), false, loader)
        }
    }

    fun instantiateActivity(className: String, intent: Intent): Activity =
        withPocketLoader(loader) {
            val factory = componentFactory
            if (factory != null) {
                val method = factory.javaClass.getMethod(
                    "instantiateActivity", ClassLoader::class.java, String::class.java, Intent::class.java
                )
                return@withPocketLoader invokeReflectively(
                    method, factory, loader, className, intent
                ) as Activity
            }
            Class.forName(className, true, loader)
                .getDeclaredConstructor()
                .newInstance() as? Activity
                ?: throw IllegalStateException("$className is not an Activity")
        }

    fun sharedPreferences(
        name: String,
        mode: Int,
        deviceProtected: Boolean = false
    ): SharedPreferences {
        val store = PocketIdentities.preferenceStoreName(recordId, name, deviceProtected)
        preferenceStores += store to deviceProtected
        val owner = if (deviceProtected) {
            hostAppContext.createDeviceProtectedStorageContext()
        } else hostAppContext
        return owner.getSharedPreferences(store, mode)
    }

    /** Clears Android's in-memory preference caches and persists the cleared XML off the main thread. */
    fun clearPreferences() {
        val stores = preferenceStores.toList()
        preferenceStores.clear()
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        stores.forEach { (store, deviceProtected) ->
            runCatching {
                val owner = if (deviceProtected) {
                    hostAppContext.createDeviceProtectedStorageContext()
                } else hostAppContext
                val editor = owner.getSharedPreferences(store, Context.MODE_PRIVATE).edit().clear()
                if (onMain) editor.apply() else editor.commit()
            }
        }
    }

    fun hostContext(): Context = hostAppContext

    private fun instantiateApplication(className: String): Application {
        if (className == "android.app.Application") return Application()
        return withPocketLoader(loader) {
            val factory = componentFactory
            if (factory != null) {
                val method = factory.javaClass.getMethod(
                    "instantiateApplication", ClassLoader::class.java, String::class.java
                )
                return@withPocketLoader invokeReflectively(
                    method, factory, loader, className
                ) as Application
            }
            Class.forName(className, true, loader)
                .getDeclaredConstructor()
                .newInstance() as? Application
                ?: throw IllegalStateException("$className is not an Application")
        }
    }

    /**
     * A foreign package's LoadedApk in this process never receives an
     * Application, so a raw ContextImpl of the source package answers
     * getApplicationContext() with the process-wide application — OEA itself.
     * Device Info's BATTERY_CHANGED receiver resolved a guest string against
     * OEA's resources and died with Resources$NotFoundException (log
     * 2026-12-21). Publish the guest Application there so raw source contexts
     * answer with the guest identity.
     */
    private fun publishSourceApplication(created: Application) {
        runCatching {
            val contextImpl = Class.forName("android.app.ContextImpl")
            val loadedApk = PocketFrameworkAccess.declaredField(contextImpl, "mPackageInfo")
                .apply { isAccessible = true }
                .get(sourceContext) ?: return
            PocketFrameworkAccess.declaredField(Class.forName("android.app.LoadedApk"), "mApplication")
                .apply { isAccessible = true }
                .set(loadedApk, created)
        }.onFailure { error ->
            android.util.Log.w(
                "PocketEnvironment",
                "Could not publish guest Application on $packageName LoadedApk",
                error
            )
        }
    }

    /**
     * Starts only providers that belong to this app's main process. They are
     * deliberately NOT registered in ActivityThread/ContentResolver's global
     * authority map: a Pocket must never hijack or replace the original app's
     * exported provider. Startup providers initialize against PocketContext;
     * explicit resolver calls continue to Android's real installed provider.
     */
    /**
     * A startup provider that refuses to attach must not take the whole window
     * with it.
     *
     * Providers are bookkeeping: androidx Startup, WorkManager and crash
     * reporters hook their first run here, and a Pocket that loses one loses a
     * feature. The app itself is still startable, so a failing provider is
     * reported to Stability and skipped -- the same trade Android makes when a
     * process's provider is not needed by the component being launched. Losing
     * the Application instead turns a degraded app into a window that never
     * opens.
     */
    private fun installStartupProviders(appContext: PocketContext) {
        val attach = PocketFrameworkAccess.declaredMethods(ContentProvider::class.java)
            .firstOrNull {
                it.name == "attachInfo" && it.parameterTypes.contentEquals(
                    arrayOf(Context::class.java, ProviderInfo::class.java)
                )
            }?.apply { isAccessible = true }
            ?: throw IllegalStateException("ContentProvider.attachInfo is unavailable")
        startupProviders.forEach { raw ->
            val info = ProviderInfo(raw).apply {
                name = PocketComponentPolicy.className(packageName, raw.name)
                // A ProviderInfo built without this is not the same object the
                // system would hand the provider: androidx's FileProvider does
                // `info.authority.split(";")[0]` in attachInfo and throws a
                // NullPointerException on null, which killed AEM Store before
                // its Application.onCreate ever ran.
                authority = PocketProviderAuthority.forProvider(raw.authority, packageName, name)
                applicationInfo = this@PocketEnvironment.applicationInfo
            }
            runCatching {
                val provider = instantiateProvider(info.name)
                liveProviders += provider
                invokeReflectively(attach, provider, appContext, info)
            }.onFailure { error ->
                val reason = unwrap(error)
                PocketMountDiagnostics.note(
                    recordId, packageName, "provider-skipped:${info.authority}",
                    "error=${reason.javaClass.name}: ${reason.message.orEmpty().take(400)}"
                )
                android.util.Log.w(
                    "PocketEnvironment",
                    "Startup provider ${info.name} (${info.authority}) did not attach in $packageName",
                    reason
                )
            }
        }
    }

    private fun instantiateProvider(className: String): ContentProvider = withPocketLoader(loader) {
        val factory = componentFactory
        if (factory != null && android.os.Build.VERSION.SDK_INT >= 28) {
            val method = factory.javaClass.getMethod(
                "instantiateProvider", ClassLoader::class.java, String::class.java
            )
            return@withPocketLoader invokeReflectively(method, factory, loader, className) as ContentProvider
        }
        Class.forName(className, true, loader)
            .getDeclaredConstructor().newInstance() as? ContentProvider
            ?: throw IllegalStateException("$className is not a ContentProvider")
    }

    private fun shutdownProviders() {
        while (liveProviders.isNotEmpty()) {
            val provider = liveProviders.removeAt(liveProviders.lastIndex)
            runCatching {
                provider.javaClass.getMethod("shutdown").invoke(provider)
            }.onFailure {
                android.util.Log.w("PocketEnvironment", "Provider shutdown failed for $packageName", it)
            }
        }
    }

    /** Main-thread cleanup for an explicit Pocket data reset. */
    fun dispose() {
        check(Looper.myLooper() == Looper.getMainLooper())
        shutdownProviders()
        application = null
    }

    /** Applies the embedded window's size qualifiers before guest Application/Activity startup. */
    @Suppress("DEPRECATION")
    fun updateConfiguration(configuration: android.content.res.Configuration) {
        pocketResources.updateConfiguration(Configuration(configuration), pocketResources.displayMetrics)
    }

    /** Same source AssetManager/package table with Android's requested configuration. */
    fun resourcesFor(configuration: android.content.res.Configuration): Resources {
        val metrics = DisplayMetrics().apply { setTo(pocketResources.displayMetrics) }
        return Resources(pocketResources.assets, metrics, Configuration(configuration))
    }

    /** Reflective by name so minSdk 26 never resolves the API-28 field/class. */
    private fun createComponentFactory(): Any? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        val factoryName = runCatching {
            ApplicationInfo::class.java.getField("appComponentFactory")
                .get(applicationInfo) as? String
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            withPocketLoader(loader) {
                Class.forName(factoryName, true, loader).getDeclaredConstructor().newInstance()
            }
        }.getOrNull()
    }

    companion object {
        /** Blocking APK/resource preparation; call off the main thread. */
        fun create(appCtx: Context, record: PocketStore.PocketRecord): PocketEnvironment {
            val rawInfo = appCtx.packageManager.getApplicationInfo(record.sourcePackage, 0)
            val apks = listOf(File(rawInfo.sourceDir)) +
                (rawInfo.splitSourceDirs?.map { File(it) } ?: emptyList())
            val splitNames = rawInfo.splitSourceDirs.orEmpty().map { File(it).name }
                .filter { it.length <= 100 && it.all { c -> c.isLetterOrDigit() || c in "._-" } }
                .take(8).joinToString(",").ifBlank { "none" }
            val abi = android.os.Build.SUPPORTED_ABIS.take(4).joinToString(",")
            val bits = if (android.os.Process.is64Bit()) "64" else "32"
            PocketNativeLookupEvidence.start(record.id, "processBits=$bits deviceAbis=$abi splits=$splitNames nativeDirPresent=${rawInfo.nativeLibraryDir?.let { File(it).isDirectory } == true}")
            val identity = PocketIdentities.build(
                appCtx.filesDir, record.id, record.sourcePackage, apks
            )
            @Suppress("DEPRECATION")
            val source = runCatching {
                appCtx.createPackageContext(
                    record.sourcePackage,
                    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
                )
            }.getOrNull() ?: appCtx

            // Accessing source.classLoader can run the source app's
            // AppComponentFactory.instantiateClassLoader, not just Android code.
            // Some factories construct a Handler and require the main Looper.
            // Only move it to main inside a disposable guest process: on older
            // devices the compatibility renderer shares Home's main thread and
            // untrusted initialization could freeze the launcher.
            val nativeLoader = if (source === appCtx) null else {
                val guestProcess = android.os.Build.VERSION.SDK_INT >= 33 &&
                    PocketGuestSlots.isGuestProcess(android.app.Application.getProcessName())
                if (guestProcess) {
                    val mainLooper = Looper.getMainLooper()
                    pocketMainThreadCall(
                        isMainThread = Looper.myLooper() == mainLooper,
                        post = { Handler(mainLooper).post(it) },
                        timeoutMs = 15_000L
                    ) { source.classLoader }
                } else source.classLoader
            }
            val libDir = rawInfo.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let { File(it) }
            val loader = PocketRuntime.createClassLoader(
                apks.first(), apks.drop(1), libDir,
                sharedLibraries = rawInfo.sharedLibraryFiles?.toList().orEmpty(),
                nativeLoader = nativeLoader,
                onNativeLookup = { name, sourceName -> PocketNativeLookupEvidence.lookup(record.id, name, sourceName) }
            )
            val resources = if (source !== appCtx) {
                source.resources
            } else {
                PocketRuntime.createResources(
                    apks.first(), apks.drop(1), File(appCtx.applicationInfo.sourceDir), appCtx.resources
                )
            }
            val isolatedInfo = ApplicationInfo(rawInfo).apply {
                dataDir = identity.dataDir.absolutePath
                deviceProtectedDataDir = File(identity.dataDir, "device_protected").absolutePath
            }
            // credentialProtectedDataDir exists since API 24 but is @hide and
            // therefore absent from Google's public compileSdk stub.
            runCatching {
                PocketFrameworkAccess.declaredField(
                    ApplicationInfo::class.java, "credentialProtectedDataDir"
                ).apply { isAccessible = true }
                    .set(isolatedInfo, identity.dataDir.absolutePath)
            }.onFailure {
                android.util.Log.w("PocketEnvironment", "CE ApplicationInfo path was not available", it)
            }
            File(isolatedInfo.deviceProtectedDataDir, "files").mkdirs()
            val applicationProcess = rawInfo.processName?.takeIf { it.isNotBlank() } ?: record.sourcePackage
            val declaredProviders = runCatching {
                appCtx.packageManager.getPackageInfo(record.sourcePackage, PackageManager.GET_PROVIDERS)
                    .providers.orEmpty().toList()
            }.getOrElse { error ->
                android.util.Log.w("PocketEnvironment", "Could not read ${record.sourcePackage} providers", error)
                emptyList()
            }
            val startupProviders = declaredProviders.filter { provider ->
                PocketStartupPolicy.shouldStartInMainProcess(
                    PocketStartupPolicy.ProviderContract(
                        packageName = provider.packageName ?: record.sourcePackage,
                        className = provider.name.orEmpty(),
                        processName = provider.processName,
                        enabled = provider.enabled,
                        applicationEnabled = provider.applicationInfo?.enabled ?: rawInfo.enabled,
                        multiprocess = provider.multiprocess
                    ),
                    applicationProcessName = applicationProcess
                )
            }
            return PocketEnvironment(
                recordId = record.id,
                packageName = record.sourcePackage,
                sourceContext = source,
                hostAppContext = appCtx.applicationContext,
                identity = identity,
                loader = loader,
                pocketResources = resources,
                applicationInfo = isolatedInfo,
                startupProviders = startupProviders
            )
        }

        private fun invokeReflectively(
            method: java.lang.reflect.Method,
            receiver: Any?,
            vararg args: Any?
        ): Any? = try {
            method.invoke(receiver, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }
}

internal fun unwrap(error: Throwable): Throwable =
    (error as? InvocationTargetException)?.targetException ?: error
