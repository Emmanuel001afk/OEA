package com.oea.launcher.pocket

/**
 * Manifest component rules kept free of Android stubs for JVM regression tests.
 * An activity-alias is a launch identity, not a DEX class: ActivityThread keeps
 * it on the Intent but instantiates ActivityInfo.targetActivity.
 */
internal object PocketComponentPolicy {
    data class LaunchTarget(
        val requestedClassName: String,
        val instanceClassName: String
    )

    fun className(packageName: String, declared: String): String {
        val name = declared.trim()
        require(name.isNotEmpty()) { "Blank component class in $packageName" }
        return when {
            name.startsWith(".") -> packageName + name
            '.' in name -> name
            else -> "$packageName.$name"
        }
    }

    fun launchTarget(packageName: String, requested: String, targetActivity: String? = null): LaunchTarget {
        val alias = className(packageName, requested)
        val actual = targetActivity?.takeIf { it.isNotBlank() }
            ?.let { className(packageName, it) }
            ?: alias
        return LaunchTarget(alias, actual)
    }
}

/** Which manifest providers Android would create in the app's main process. */
internal object PocketStartupPolicy {
    data class ProviderContract(
        val packageName: String,
        val className: String,
        val processName: String?,
        val enabled: Boolean,
        val applicationEnabled: Boolean,
        val multiprocess: Boolean = false
    )

    fun shouldStartInMainProcess(
        contract: ProviderContract,
        applicationProcessName: String
    ): Boolean {
        if (!contract.enabled || !contract.applicationEnabled || contract.multiprocess) return false
        if (contract.className.isBlank()) return false
        val ownerProcess = contract.processName?.takeIf { it.isNotBlank() } ?: applicationProcessName
        // `:push`, `:remote` and fully named secondary processes do not run in
        // a Pocket's emulated main process. Starting them here would duplicate
        // push/sync services that Android already owns in the original app.
        return ownerProcess == applicationProcessName
    }
}
