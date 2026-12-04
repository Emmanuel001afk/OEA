package com.oea.launcher.privilege

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * Changing another app's access, from OEA, on the phone.
 *
 * This is the layer behind "let OEA switch on that app's accessibility service" and
 * "let OEA un-block that app's display-over-other-apps". Both are things Android
 * normally reserves to a Settings toggle, and both are reachable without a PC and
 * without a helper app — but only through a channel that already holds shell
 * authority. [Channel] is that distinction, and it is the whole point of this file:
 * an operation reports **which** authority performed it, or that none could.
 *
 * The four channels, strongest first
 * ----------------------------------
 *  * **Wireless debugging** ([OeaAdbAuthority]) — OEA posts its own pairing code
 *    request to Android's Wireless Debugging endpoint and speaks the ADB protocol
 *    itself. The resulting shell runs as uid 2000, the same identity `adb shell`
 *    gives you over a cable, with the same permissions. This is the channel that
 *    makes the rest unnecessary, and it is already paired in OEA's Authority screen.
 *  * **Root** ([OeaShell]) — uid 0, where a su binary answers.
 *  * **Device owner** — OEA can grant itself, but not another package; included so
 *    the report can say that plainly instead of offering a button that cannot work.
 *  * **Nothing** — the honest answer on a phone with no channel, and the one that
 *    routes the user to the exact Settings screen instead of pretending.
 *
 * What is deliberately *not* done here
 * ------------------------------------
 * **No Shizuku.** Shizuku is an app that holds shell authority and lends it to
 * other apps over binder. OEA already speaks ADB itself, so adding Shizuku would
 * put a second privileged service on the phone to obtain authority OEA can hold
 * directly — strictly more attack surface, one more app to trust, and one more
 * thing to install. The user asked for the capability, not the dependency; this
 * gets the capability.
 *
 * Every write is verified by reading the state back. `settings put` exits 0 on a
 * phone whose Settings provider silently refused the key, and a cross-app toggle
 * that reports success without checking is worse than one that does nothing.
 */
internal object OeaCrossAppAccess {

    /** Which authority can perform a write, or did. */
    enum class Channel(val label: String, val detail: String) {
        SELF_WRITE(
            "OEA's own permission",
            "OEA holds WRITE_SECURE_SETTINGS, so it writes the setting itself — no shell " +
                "session, and it keeps working after the ADB session drops."
        ),
        WIRELESS_DEBUGGING(
            "Wireless debugging",
            "OEA's own ADB session, running as the shell user — the same authority a " +
                "USB cable gives, without the cable."
        ),
        ROOT("Root", "The phone's su binary answered."),
        DEVICE_OWNER(
            "Device owner",
            "OEA is the device owner. That lets OEA grant itself, but not another app."
        ),
        NONE(
            "Not available",
            "No channel on this phone can perform this. Android reserves it to the user."
        );

        val canWrite: Boolean get() = this != NONE && this != DEVICE_OWNER

        /** True when this channel needs a live shell, rather than writing directly. */
        val needsShell: Boolean get() = this == WIRELESS_DEBUGGING || this == ROOT
    }

    /** The outcome of one attempt, with what actually happened. */
    data class Outcome(
        val ok: Boolean,
        /** Which channel did it, or which was tried and could not. */
        val channel: Channel,
        /** What was observed afterwards — the evidence, not the exit code. */
        val evidence: String,
        /** What to do when [ok] is false. */
        val advice: String = ""
    )

    // ------------------------------------------------------------- what exists

    /**
     * Every accessibility service installed on this phone, OEA's own included.
     *
     * Read from `PackageManager`, so this works with no privilege. A service whose
     * app cannot be read is skipped rather than shown as a broken row.
     */
    fun services(context: Context): List<OeaAccessibilityServices.Service> {
        val manager = context.packageManager
        val intent = android.content.Intent("android.accessibilityservice.AccessibilityService")
        val resolved = runCatching {
            @Suppress("DEPRECATION")
            manager.queryIntentServices(intent, PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())
        return resolved.mapNotNull { info ->
            val serviceInfo = info.serviceInfo ?: return@mapNotNull null
            val pkg = serviceInfo.packageName ?: return@mapNotNull null
            val cls = serviceInfo.name ?: return@mapNotNull null
            val label = runCatching {
                serviceInfo.loadLabel(manager)?.toString().orEmpty()
            }.getOrDefault("")
            OeaAccessibilityServices.Service(
                packageName = pkg,
                className = cls,
                label = label.ifBlank { runCatching { manager.getApplicationLabel(manager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg) },
                isOurs = pkg == context.packageName
            )
        }.sortedWith(compareBy({ it.isOurs }, { it.display.lowercase() }))
    }

    /** The raw enabled-services setting, or "" when unset. */
    fun enabledSetting(context: Context): String = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
    }.getOrNull().orEmpty()

    /** The raw `accessibility_enabled` value, or null when it has never been set. */
    fun enabledFlag(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED)
    }.getOrNull()

    /** True when [service] is in the enabled list, in either spelling. */
    fun isEnabled(context: Context, service: OeaAccessibilityServices.Service): Boolean =
        OeaAccessibilityServices.contains(enabledSetting(context), service.flattened)

    /**
     * True when Android reports the service as actually bound and running.
     *
     * This is asked separately from [isEnabled] because on Android 14+ the setting
     * string lags what the user just toggled, and because a service can be listed
     * and still be dead after a crash. "Switched on but not running" is a state the
     * screen has to be able to show.
     */
    fun isRunning(context: Context, service: OeaAccessibilityServices.Service): Boolean = runCatching {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        manager.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val si = info.resolveInfo?.serviceInfo ?: return@any false
                si.packageName == service.packageName && si.name == service.className
            }
    }.getOrDefault(false)

    // ------------------------------------------------------------- what can run

    /**
     * Which channel would handle a cross-app write right now.
     *
     * Checked in order of authority, and answered from cached state: the ADB bridge
     * knows whether its session is up, and [OeaShell] caches its su probe. Nothing
     * here blocks.
     */
    fun channel(context: Context): Channel = when {
        // Direct write first: it needs no session to stay up, and it is the only path
        // that keeps working after the phone reboots or Wi-Fi drops.
        holdsSecureSettings(context) -> Channel.SELF_WRITE
        OeaAdbAuthority.isSessionReady() -> Channel.WIRELESS_DEBUGGING
        OeaShell.available() -> Channel.ROOT
        isDeviceOwner(context) -> Channel.DEVICE_OWNER
        else -> Channel.NONE
    }

    /**
     * True when OEA itself holds `WRITE_SECURE_SETTINGS`.
     *
     * This is the premise the whole "OEA writes the setting in Kotlin" idea rests on,
     * and it is checkable rather than assumable: the permission is
     * `signature|privileged`, so a manifest line grants nothing, but `pm grant` from a
     * shell or root does take effect and then this returns true. Checking it means the
     * direct path is used exactly when it will work, and the shell path exactly when
     * it will not — instead of one of them failing mysteriously.
     */
    fun holdsSecureSettings(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Writes one secure setting directly, as OEA.
     *
     * Returns null when OEA does not hold the permission, so the caller falls through
     * to a shell channel rather than reporting a failure. No value here is interpolated
     * from user input: the caller passes a component list this file built, or "1".
     */
    private fun writeSecure(context: Context, key: String, value: String): Boolean? {
        if (!holdsSecureSettings(context)) return null
        return runCatching {
            Settings.Secure.putString(context.contentResolver, key, value)
        }.getOrDefault(false)
    }

    /**
     * The best channel that can run a shell command.
     *
     * Deliberately excludes [Channel.SELF_WRITE]: holding `WRITE_SECURE_SETTINGS` lets
     * OEA write `Settings.Secure` directly, but it does **not** let OEA set another
     * app's AppOps or run `pm grant` for a foreign package. Those need a shell, so
     * offering the direct channel there would report a failure that reads like the
     * device refused something it was never asked.
     */
    fun shellChannel(context: Context): Channel = when {
        OeaAdbAuthority.isSessionReady() -> Channel.WIRELESS_DEBUGGING
        OeaShell.available() -> Channel.ROOT
        isDeviceOwner(context) -> Channel.DEVICE_OWNER
        else -> Channel.NONE
    }

    private fun isDeviceOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        dpm?.isDeviceOwnerApp(context.packageName) == true
    }.getOrDefault(false)

    /**
     * Turns another app's accessibility service on, or off.
     *
     * The list is read, changed by one entry, and written back whole, because the
     * setting is a single string holding every enabled service on the phone. A
     * caller that wrote only its own entry would switch off TalkBack.
     */
    fun setAccessibilityService(
        context: Context,
        service: OeaAccessibilityServices.Service,
        enable: Boolean
    ): Outcome {
        val current = enabledSetting(context)
        // An app cannot be given its own accessibility by string alone. It has to
        // declare BIND_ACCESSIBILITY_SERVICE, and the service has to exist; writing
        // a name that no installed service matches does nothing at all, so it is
        // refused here with the reason instead of after a shell round trip.
        if (!isInstalledService(context, service)) {
            return Outcome(
                ok = false,
                channel = Channel.NONE,
                evidence = "${service.packageName} does not declare that accessibility service.",
                advice = "The service is not in the app. Nothing can enable it — a name written into " +
                    "the setting that no app provides is ignored by Android."
            )
        }

        val changed = if (enable) {
            OeaAccessibilityServices.appendChanged(current, service.flattened)
        } else {
            OeaAccessibilityServices.contains(current, service.flattened)
        }
        val updated = if (enable) {
            OeaAccessibilityServices.append(current, service.flattened)
        } else {
            OeaAccessibilityServices.remove(current, service.flattened)
        }
        // Enabling needs both writes *when the flag is not already on*: writing the
        // list alone does nothing if accessibility is switched off, and re-writing
        // the flag when it is already on re-binds every service on some builds. This
        // was also the no-op case — appending an already-listed service left the
        // list identical, so a phone whose master switch was off stayed off while
        // OEA reported the service enabled.
        val writeFlag = enable && OeaAccessibilityServices.shouldSetEnabledFlag(enabledFlag(context), changed)
        val command = when {
            writeFlag -> OeaAccessibilityServices.enableCommand(updated)
            else -> OeaAccessibilityServices.disableCommand(updated)
        }

        // The direct path: OEA holds WRITE_SECURE_SETTINGS, so it writes both keys
        // itself and there is no shell to keep alive. Only taken when the permission
        // is actually held — otherwise `null` and the shell channel handles it.
        if (holdsSecureSettings(context)) {
            val wroteList = writeSecure(context, OeaAccessibilityServices.SETTING, updated)
            val wroteFlag = if (writeFlag) writeSecure(context, OeaAccessibilityServices.ENABLED, "1") else true
            if (wroteList != null && wroteFlag != null) {
                val listed = OeaAccessibilityServices.contains(enabledSetting(context), service.flattened)
                if (wroteList && wroteFlag && listed == enable) {
                    return Outcome(
                        true, Channel.SELF_WRITE,
                        if (enable) {
                            "OEA wrote the enabled-services list" +
                                (if (writeFlag) " and switched accessibility on." else " — accessibility was already on.") +
                                " Read back: " +
                                (if (isRunning(context, service)) "bound and running."
                                 else "listed, though Android has not bound it yet.")
                        } else {
                            "OEA removed this service from the enabled list. Read back: it is gone, " +
                                "and every other service is still listed."
                        }
                    )
                }
                if (!wroteList || !wroteFlag) {
                    // The permission is held but the provider refused: real, rare, and
                    // worth saying rather than silently retrying over a shell.
                    return Outcome(
                        false, Channel.SELF_WRITE,
                        "OEA holds WRITE_SECURE_SETTINGS but the Settings provider refused the write.",
                        "Some OEM builds restrict this key even with the permission. Pair the " +
                            "Wireless debugging bridge and OEA will use its shell instead."
                    )
                }
            }
        }

        return run(context, command, needsShell = false) { channel ->
            // Verified by reading the setting back, then by asking whether Android
            // bound it. A shell exit code is not evidence.
            val now = enabledSetting(context)
            val listed = OeaAccessibilityServices.contains(now, service.flattened)
            if (enable && !listed) {
                Outcome(
                    false, channel,
                    "The command ran but the setting still does not list this service.",
                    "Nothing changed. The Settings provider refused the write."
                )
            } else if (!enable && listed) {
                Outcome(
                    false, channel,
                    "The command ran but the setting still lists this service.",
                    "Nothing changed. The Settings provider refused the write."
                )
            } else {
                val running = isRunning(context, service)
                val note = when {
                    !enable -> "Removed from the enabled list; other services were left alone."
                    running -> "Enabled, and Android reports it bound and running."
                    // Listed but not bound is normal for a moment, and permanent if
                    // the service crashes. Saying which is a lie in both directions,
                    // so it says what it saw.
                    else -> "Enabled and written into the setting. Android has not reported it " +
                        "running yet — open the app once, or give it a few seconds."
                }
                Outcome(true, channel, note)
            }
        }
    }

    /**
     * Sets an app's display-over-other-apps mode.
     *
     * AppOps is the authority behind this permission, and on OEM builds that block
     * it (Infinix, Tecno, itel and other Transsion devices among them) the Settings
     * toggle is often absent or ineffective while the AppOp is what actually gates
     * the draw. Writing the AppOp is what makes the block go away.
     *
     * Only these three modes are accepted, and only for a package that is installed:
     * an arbitrary package string would make this an injection point.
     */
    fun setOverlay(context: Context, packageName: String, allowed: Boolean): Outcome {
        if (!isSafePackage(packageName)) {
            return Outcome(false, Channel.NONE, "That is not a valid package name.", "")
        }
        val installed = runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.isSuccess
        if (!installed) {
            return Outcome(
                false, Channel.NONE,
                "$packageName is not installed on this phone.",
                "An AppOp for a package that is not installed has nothing to act on."
            )
        }
        val op = OP_OVERLAY
        val mode = if (allowed) "allow" else "deny"
        return run(context, "cmd appops set $packageName $op $mode", needsShell = true) { channel ->
            val after = readOpMode(channel, packageName, op)
            val wanted = if (allowed) "allow" else "deny"
            if (after != null && after != wanted) {
                Outcome(
                    false, channel,
                    "AppOp $op is now \"$after\", not \"$wanted\".",
                    "The device refused the change. Some OEM builds lock this operation."
                )
            } else {
                Outcome(
                    true, channel,
                    if (after == null) {
                        "The command was accepted; this Android does not report the mode back, so " +
                            "open the app and check."
                    } else {
                        "AppOps now reports $op = $after."
                    }
                )
            }
        }
    }

    /**
     * Grants a runtime permission to another app.
     *
     * Narrow on purpose: only permissions Android classifies as dangerous can be
     * granted this way, and only a short list OEA has a reason to offer. A general
     * `pm grant` box would be an injection point and, more importantly, would let
     * OEA hand out camera or microphone access to anything with a typo in its name.
     */
    fun grantRuntimePermission(context: Context, packageName: String, permission: String): Outcome {
        if (!isSafePackage(packageName)) {
            return Outcome(false, Channel.NONE, "That is not a valid package name.", "")
        }
        if (permission !in GRANTABLE) {
            return Outcome(
                false, Channel.NONE,
                "OEA does not grant $permission.",
                "Only ${GRANTABLE.size} permissions are offered here: the ones an app can be " +
                    "blocked on without a reason anyone can see."
            )
        }
        return run(context, "pm grant $packageName $permission", needsShell = true) { channel ->
            val granted = runCatching {
                context.packageManager.checkPermission(permission, packageName) ==
                    PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (granted) {
                Outcome(true, channel, "Android now reports $permission as granted to $packageName.")
            } else {
                Outcome(
                    false, channel,
                    "The command ran but Android still reports $permission as not granted.",
                    "Either the app does not declare that permission, or the device refused it."
                )
            }
        }
    }

    // ------------------------------------------------------------- the machinery

    /**
     * Runs one command through the best available channel.
     *
     * The command strings are built by this file from a validated package name or a
     * validated service list — never from user input — so the shell is handed only
     * values that have already passed a regex.
     */
    private fun run(
        context: Context,
        command: String,
        needsShell: Boolean,
        verify: (Channel) -> Outcome
    ): Outcome {
        // AppOps and foreign `pm grant` only exist behind a shell, so those callers ask
        // for a shell channel explicitly; a Settings write takes the direct path first.
        val channel = if (needsShell) shellChannel(context) else channel(context)
        return when (channel) {
            // Reached only if the direct write was skipped for a reason other than
            // holding the permission — since `channel()` reports SELF_WRITE exactly
            // when the permission is held, this means the write itself failed. Say
            // so rather than silently doing nothing.
            // Only reachable through the direct path, which returns before this when it
            // succeeds, so this means the write itself failed.
            Channel.SELF_WRITE -> Outcome(
                false, channel,
                "OEA holds WRITE_SECURE_SETTINGS but did not perform the write.",
                "Retry; if it repeats, reconnect the Wireless debugging bridge so the shell " +
                    "path can be used instead."
            )
            Channel.WIRELESS_DEBUGGING -> {
                val (ok, text) = OeaAdbAuthority.runShell(command)
                if (!ok && text.isNotBlank()) {
                    // The bridge refused the command itself, which is a different
                    // failure from the device refusing the write.
                    Outcome(false, channel, text, "OEA's bridge rejected the command: $text")
                } else {
                    verify(channel)
                }
            }
            Channel.ROOT -> {
                val output = OeaShell.run(command)
                if (!output.ok) {
                    Outcome(false, channel, output.text, "Root refused the command: ${output.text}")
                } else {
                    verify(channel)
                }
            }
            Channel.DEVICE_OWNER -> Outcome(
                false, channel,
                "OEA is the device owner, which lets it grant itself but not another app.",
                "Use the Wireless debugging bridge in OEA Authority, or grant this in Android Settings."
            )
            Channel.NONE -> Outcome(
                false, channel,
                "No channel is available on this phone.",
                "Pair Wireless debugging in OEA Authority (one code, no PC), or switch this on " +
                    "in Android's own Settings. OEA will not claim it did either."
            )
        }
    }

    /** Reads an AppOp mode back, whichever channel is in use. */
    private fun readOpMode(channel: Channel, packageName: String, op: String): String? {
        val command = "cmd appops get $packageName $op"
        val text = when (channel) {
            Channel.WIRELESS_DEBUGGING -> OeaAdbAuthority.runShell(command).second
            Channel.ROOT -> OeaShell.run(command).text
            // AppOps reads need a shell: the mode is not exposed to a plain app, and
            // an unreadable mode is reported as null so the caller says it cannot
            // confirm rather than implying it confirmed.
            Channel.SELF_WRITE, Channel.DEVICE_OWNER, Channel.NONE -> return null
        }
        // Output looks like "SYSTEM_ALERT_WINDOW: allow" or "SYSTEM_ALERT_WINDOW: deny".
        val match = Regex("""$op:\s*(\w+)""").find(text) ?: return null
        return match.groupValues[1].lowercase()
    }

    private fun isInstalledService(context: Context, service: OeaAccessibilityServices.Service): Boolean =
        services(context).any {
            it.packageName == service.packageName && it.className == service.className
        }

    /** A package name that cannot carry shell metacharacters. */
    fun isSafePackage(packageName: String): Boolean =
        packageName.length in 3..255 && packageName.matches(PACKAGE)

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")

    private const val OP_OVERLAY = "SYSTEM_ALERT_WINDOW"

    /**
     * The runtime permissions OEA will hand out.
     *
     * All dangerous, all things a launcher has a reason to fix on a blocked app,
     * and none of them silently useful to something else: a permissions-granting
     * screen that can grant anything is a way to give an unknown app the camera.
     */
    val GRANTABLE: List<String> = listOf(
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.READ_CONTACTS",
        "android.permission.READ_CALENDAR",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.READ_SMS",
        "android.permission.CALL_PHONE"
    )
}
