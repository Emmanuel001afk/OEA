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

    /** PackageManager's current launcher wins after an update; lookup failure preserves history. */
    fun reconciledClassName(packageName: String, stored: String, installed: String?): String =
        installed?.takeIf { it.isNotBlank() }?.let { className(packageName, it) } ?: stored

    fun launchTarget(packageName: String, requested: String, targetActivity: String? = null): LaunchTarget {
        val alias = className(packageName, requested)
        val actual = targetActivity?.takeIf { it.isNotBlank() }
            ?.let { className(packageName, it) }
            ?: alias
        return LaunchTarget(alias, actual)
    }
}

/**
 * Which authority an emulated provider is attached under.
 *
 * Android hands every provider the authority its manifest declares. The
 * providers OEA starts at Pocket startup are deliberately NOT registered in the
 * resolver (registering them would let a Pocket replace the original app's
 * exported provider), so the authority only has to be the app's own and
 * non-empty -- but it does have to be present.
 *
 * androidx's `FileProvider` reads it unconditionally:
 *
 * ```
 * final String authority = info.authority.split(";")[0];
 * ```
 *
 * and a Pocket whose `ProviderInfo` carried no authority therefore died in
 * `FileProvider.attachInfo` with
 * `NullPointerException: Attempt to invoke virtual method 'java.lang.String[]
 * java.lang.String.split(java.lang.String)' on a null object reference`
 * before `Application.onCreate` ran. AEM Store is the app that found it.
 */
internal object PocketProviderAuthority {
    fun forProvider(declared: String?, packageName: String, className: String): String {
        declared?.split(';')?.firstOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        // Android's own default when a manifest omits it is the class name
        // itself (ContentProvider's constructor derives it that way); a class
        // name is always non-empty here because blank classes never start.
        return className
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

/**
 * What a Pocket failure should say when the failure is inside the app's own code.
 *
 * Infinix's bundled Clock (`com.transsion.deskclock`) crashes in Pocket on
 * `DeskClock.onCreate` with
 *
 * ```
 * NullPointerException: Attempt to invoke virtual method 'e1.i$a e1.g.b()'
 *   on a null object reference
 * ```
 *
 * The frame is the app's own: `e1.g.b()` returns a settings object that the
 * vendor's DeskClock expects somebody — its own process bootstrap, its launcher
 * activity, or a `:remote` service — to have created. A Pocket runs the activity
 * in a process it did not bootstrap, so the object is null and the app throws.
 * Nothing in OEA can supply that object, and a retry changes nothing.
 *
 * Saying so is the difference between a user retrying forever and a user
 * opening the installed app. OEA still opens the app itself when it can — the
 * UI keeps "Open installed app" as the first action — this only stops the
 * message from implying that the launcher broke.
 */
internal object PocketGuestFailureGuidance {
    private val VENDOR_DESKCLOCK = Regex(
        """^com\.(transsion|mediatek|oplus|miui|vivo|oppo|huawei|honor|samsung|sec)\.""",
        RegexOption.IGNORE_CASE
    )

    /**
     * True for the crash shape the vendor Clock shows: a NullPointerException
     * whose only frames belong to the app and the framework, at application or
     * view creation — i.e. the app threw before Pocket handed it a window.
     */
    fun isAppInternalCrash(packageName: String, errorClass: String, message: String, frameClasses: List<String>): Boolean {
        if (!VENDOR_DESKCLOCK.containsMatchIn(packageName)) return false
        if (!errorClass.endsWith("NullPointerException")) return false
        if (frameClasses.isEmpty()) return false
        // The thrown frame must be the app's or the framework's; an OEA/Pocket
        // frame in the trace would mean the fault really is ours.
        val foreign = frameClasses.any {
            it.startsWith("com.oea.launcher.pocket.") || it.startsWith("com.oea.launcher.hns.")
        }
        if (foreign) return false
        if (message.isBlank()) return false
        return frameClasses.any { it.startsWith(packageName) }
    }

    /** The one sentence that turns this failure into a decision. */
    fun sentence(displayLabel: String, packageName: String): String =
        "$displayLabel's own code throws before its window is created; that happens inside the app " +
            "and cannot be fixed from OEA. It starts normally as the installed app. " +
            "(This is a $packageName bug, not a Pocket startup fault.)"

    /**
     * Android identity failures have a different workaround from an app bug.
     * Keep these signatures narrow: a generic AssertionError or SecurityException
     * must still be retried/diagnosed normally.
     */
    fun isProcessNameRejection(errorClass: String, message: String): Boolean =
        errorClass.endsWith("AssertionError") &&
            Regex("The process name\\s+\\S+\\s+is not allowed to start").containsMatchIn(message)

    fun isPendingIntentUidRejection(errorClass: String, message: String, packageName: String): Boolean =
        errorClass.endsWith("SecurityException") &&
            message.contains("getIntentSender()") &&
            message.contains("is not allowed to send as package $packageName")

    fun isIdentityBoundaryFailure(errorClass: String, message: String, packageName: String): Boolean =
        isProcessNameRejection(errorClass, message) ||
            isPendingIntentUidRejection(errorClass, message, packageName)

    /** Explain why retrying the same Pocket process cannot fix these two faults. */
    fun identityBoundarySentence(
        displayLabel: String,
        packageName: String,
        errorClass: String,
        message: String
    ): String? =
        when {
            isProcessNameRejection(errorClass, message) ->
                "$displayLabel rejected OEA's Android process name. Pocket runs in OEA's process and UID, " +
                    "so OEA cannot satisfy that process-identity check without impersonating $packageName. " +
                    "Use the installed app for its own Android identity; the Pocket data was kept."
            isPendingIntentUidRejection(errorClass, message, packageName) ->
                "Android rejected a broadcast PendingIntent because Pocket runs under OEA's UID, not $packageName's UID. " +
                    "Use the installed $displayLabel for the app's own identity; the Pocket data was kept."
            else -> null
        }
}
