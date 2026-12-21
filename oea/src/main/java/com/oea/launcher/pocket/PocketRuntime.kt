package com.oea.launcher.pocket

import java.io.File

/** Which side of a pocket class loader answers for a class name first. */
internal enum class Delegation { PARENT, APP }

/**
 * The delegation rules for a pocket instance's class loader — the decision
 * logic above the Android loader, written where it can be unit-tested.
 *
 * A pocket app's code loads inside OEA's process, so two copies of many
 * libraries exist in the same VM: the app's, packed in its dex, and OEA's,
 * already loaded. Class loading decides which copy wins, and getting it
 * wrong is not a bug but a different app:
 *
 *  - **Parent-first** — everything that must exist exactly once per process:
 *    the platform (`java.`, `android.`, `dalvik.`, `org.json.`), and OEA's
 *    own code (`com.oea.`). An app that bundled a class under these
 *    namespaces must never shadow them: one `java.lang.String` copy is a
 *    curiosity, one `com.oea.` copy is an app rewriting its host.
 *  - **App-first** — everything else, including the libraries the app *did*
 *    bundle (`androidx.`, `kotlin.`, `kotlinx.`, `okhttp3.` …). Parent-first
 *    here would silently run the app against OEA's versions of its own
 *    dependencies — version skew that fails three screens deep instead of
 *    at startup. Two copies of kotlinx.coroutines in one process is normal;
 *    class loaders keep their statics apart.
 *
 * The adapter in [PocketRuntime.createClassLoader] falls back to the other
 * side when the primary side has no answer (`ClassNotFoundException`), so a
 * missing class degrades to "found it elsewhere" rather than dying — the
 * rules above decide the *first* choice, which is the one that matters.
 */
internal object PocketClassLoaderPolicy {

    private val parentFirstPrefixes = listOf(
        "java.", "javax.", "jdk.", "sun.", "com.sun.",
        "android.", // the framework — NOT androidx, which apps bundle themselves
        "dalvik.", "libcore.", "org.json.",
        "com.oea."  // the host: the app never provides its host's classes
    )

    fun delegationFor(className: String): Delegation =
        if (parentFirstPrefixes.any { className.startsWith(it) }) Delegation.PARENT
        else Delegation.APP

    /**
     * The dex path for the loader: base APK first, then splits, then the
     * platform shared libraries the app declares with `uses-library` — in
     * the platform's path-separator format. `org.apache.http.legacy` is the
     * one that matters in practice: Find Hub declares it and died with
     * `NoClassDefFoundError: org.apache.http.client.HttpClient` because the
     * guest loader knew only the APKs. Files that do not exist are skipped;
     * an empty list is exactly the old path.
     */
    fun dexPath(base: File, splits: List<File>, sharedLibraries: List<String> = emptyList()): String {
        val apks = (listOf(base) + splits).map { it.absolutePath }
        val libraries = sharedLibraries.filter { it.isNotBlank() && File(it).isFile }
        return (apks + libraries).joinToString(File.pathSeparator)
    }

    /**
     * The APKs whose resources a pocket instance must see, base first.
     *
     * The caller adds the host's own APK after these, so the asset manager
     * can resolve anything shared; the app's package comes first either way.
     */
    fun assetPaths(base: File, splits: List<File>): List<File> = listOf(base) + splits

    /** Search extracted libraries first, then uncompressed libraries in each APK.
     * Only ABIs usable by this process should be supplied by the caller.
     */
    fun nativeSearchPath(base: File, splits: List<File>, libDir: File?, abis: List<String>): String? {
        val supported = abis.filter { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c in "_-" } }.distinct()
        val paths = buildList {
            libDir?.let { add(it.absolutePath) }
            for (abi in supported) for (apk in listOf(base) + splits) {
                add(apk.absolutePath + "!/lib/" + abi)
            }
        }
        return paths.takeIf { it.isNotEmpty() }?.joinToString(File.pathSeparator)
    }
}

/**
 * The runtime half of a pocket instance: the class loader and the resources
 * that give a foreign app a process to run in without installing it.
 *
 * What this deliberately does NOT do: take over `ActivityThread`, hook
 * `Instrumentation` system-wide, or touch anything outside one instance's
 * paths. The loader is constructed per instance; containment (a crash closes
 * this window, not OEA) is the barrier's job in a later slice.
 *
 * **Sign-in and sign-up are requirements, not extras** (user's standing
 * rule): everything a login flow needs runs in-process — the app's full UI
 * stack, TLS through OEA's `INTERNET` permission, and this instance's own
 * data directory for its session tokens. The one documented v1 limit is
 * WebView-based logins: the framework keeps one WebView data directory per
 * process, so a pocket app sharing it with OEA's own WebViews uses that one
 * directory. Native login UI (what WhatsApp, Telegram and most apps ship)
 * is unaffected.
 *
 * The Android-facing constructors ([createClassLoader], [createResources])
 * are thin adapters over [PocketClassLoaderPolicy] and [PocketIdentities];
 * the decisions above them are what the unit tests hold.
 */
internal object PocketRuntime {

    /**
     * The class loader for one pocket instance: parent is OEA's own loader
     * (reached through this object's defining class), dex path is the
     * app's base plus splits, native libraries come from [libDir] when the
     * app ships any.
     *
     * App-first classes are resolved inside the synchronized class-loading
     * lock like any well-behaved loader; a `ClassNotFoundException` falls
     * through to the parent's answer, so the policy decides the first try
     * and the fallback catches the rest.
     */
    fun createClassLoader(
        base: File,
        splits: List<File>,
        libDir: File?,
        sharedLibraries: List<String> = emptyList(),
        nativeLoader: ClassLoader? = null,
        onNativeLookup: (String, String) -> Unit = { _, _ -> }
    ): dalvik.system.BaseDexClassLoader {
        val parent = PocketRuntime::class.java.classLoader
        // BaseDexClassLoader, not PathClassLoader: PathClassLoader is final.
        // Four arguments, because that is the constructor this SDK's stubs
        // publish; the optimizedDirectory slot must be null on modern Android
        // (the directory has not been used since O — ART handles it) and a
        // non-null value throws at runtime.
        return object : dalvik.system.BaseDexClassLoader(
            PocketClassLoaderPolicy.dexPath(base, splits, sharedLibraries),
            null,
            PocketClassLoaderPolicy.nativeSearchPath(
                base, splits, libDir,
                (if (android.os.Process.is64Bit()) android.os.Build.SUPPORTED_64_BIT_ABIS
                else android.os.Build.SUPPORTED_32_BIT_ABIS).toList()
            ),
            parent
        ) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (PocketClassLoaderPolicy.delegationFor(name) == Delegation.APP) {
                    // One lock per loader instance, not per class: this SDK's
                    // ClassLoader stub does not publish getClassLoadingLock.
                    // Safe against lock-order cycles because the parent loader
                    // never calls back into this one while holding its locks.
                    synchronized(this) {
                        try {
                            val loaded = findLoadedClass(name) ?: findClass(name)
                            if (resolve) resolveClass(loaded)
                            return loaded
                        } catch (ignored: ClassNotFoundException) {
                            // Not in the app's dex — the parent may still have it.
                        }
                    }
                }
                return super.loadClass(name, resolve)
            }

            override fun findLibrary(libraryName: String): String? {
                fun record(source: String) { runCatching { onNativeLookup(libraryName, source) } }
                try {
                    val own = super.findLibrary(libraryName)
                    if (own != null) { record("pocket-path"); return own }
                    // A path lookup is not proof that Android loaded or registered the library.
                    val source = (nativeLoader as? dalvik.system.BaseDexClassLoader)?.findLibrary(libraryName)
                    record(if (source != null) "source-path" else "not-found")
                    return source
                } catch (error: Throwable) {
                    record("lookup-error")
                    throw error
                }
            }
        }
    }

    /**
     * A `Resources` over the app's APKs (and the host's, appended), so the
     * app's `R.layout` ids resolve against the app's own resource table
     * rather than OEA's. Constructed fresh per instance — resources are
     * stateful (configuration, density) and must not be shared.
     */
    fun createResources(
        base: File,
        splits: List<File>,
        hostApk: File,
        hostResources: android.content.res.Resources
    ): android.content.res.Resources {
        // AssetManager's constructor is package-private and addAssetPath has
        // left the public stubs; both exist at runtime and are what every
        // plugin-style loader uses, so reflection is the way through that
        // still compiles against this SDK. Slice 4 validates this on a real
        // device, where ResourcesLoader (API 30+) is the sanctioned swap-in.
        val assetClass = Class.forName("android.content.res.AssetManager")
        val assets = assetClass.getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as android.content.res.AssetManager
        val addAssetPath = assetClass.getMethod("addAssetPath", String::class.java)
        for (apk in PocketClassLoaderPolicy.assetPaths(base, splits) + hostApk) {
            addAssetPath.invoke(assets, apk.absolutePath)
        }
        return android.content.res.Resources(
            assets, hostResources.displayMetrics, hostResources.configuration
        )
    }
}
