package com.oea.launcher.privilege

/**
 * Which accessibility services exist on this phone, and which are switched on.
 *
 * This is the half of cross-app accessibility that needs no privilege at all. Any
 * app can ask `PackageManager` what accessibility services are installed and can
 * read `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`; what needs privilege is
 * *writing* that string, which is [OeaCrossAppAccess]'s job.
 *
 * Two things here exist because getting them wrong is how a "fix" breaks a phone:
 *
 * 1. **The setting is a colon-separated list of `package/class` pairs**, and the
 *    class half may be written either fully (`com.app/com.app.Service`) or with a
 *    leading dot (`com.app/.Service`). Both mean the same service. Writing the
 *    wrong form appends an entry Android silently ignores, and the user is told
 *    it was enabled when nothing changed. [sameComponent] is the comparison, and
 *    [flatten] is the canonical form written back.
 *
 * 2. **The setting is not the truth.** On Android 14+ the string can lag behind
 *    what the user just toggled. `AccessibilityManager.getEnabledAccessibilityServiceList()`
 *    reports what is actually bound, so the UI asks that for "is it running" and
 *    this for "is it switched on". The two are shown separately rather than
 *    conflated, because "switched on but not running" is a real and confusing state.
 */
internal object OeaAccessibilityServices {

    private const val SEPARATOR = ":"

    /** The security setting that holds the enabled service list. */
    const val SETTING = "enabled_accessibility_services"

    /** The setting that switches accessibility on at all. */
    const val ENABLED = "accessibility_enabled"

    /** One accessibility service, as Android names it. */
    data class Service(
        val packageName: String,
        /** Fully-qualified class name. */
        val className: String,
        val label: String,
        /** True when the app is OEA itself, which is handled by its own screen. */
        val isOurs: Boolean = false
    ) {
        /** `com.app/.TheirService` — how this is written into the setting. */
        val flattened: String
            get() {
                // Android accepts a leading-dot shorthand only when the class is in
                // the app's own package; writing the full name always works.
                val short = if (className.startsWith("$packageName.")) {
                    "." + className.removePrefix("$packageName.")
                } else {
                    className
                }
                return "$packageName/$short"
            }

        /** What the user sees in the list. */
        val display: String get() = label.ifBlank { packageName }
    }

    /**
     * Parses an `enabled_accessibility_services` value into component strings.
     *
     * Every piece is validated as `package/class`; a malformed piece is dropped
     * rather than kept, because writing a malformed piece back is how a repair
     * corrupts a list it was only supposed to append to.
     */
    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() && isWellFormed(it) }
            .distinctBy { normalise(it) }
    }

    /** True when [entry] is `package/class` or `package/.class`. */
    fun isWellFormed(entry: String): Boolean {
        val slash = entry.indexOf('/')
        if (slash <= 0 || slash == entry.length - 1) return false
        val pkg = entry.substring(0, slash)
        val cls = entry.substring(slash + 1)
        if (!pkg.matches(PACKAGE)) return false
        if (cls.startsWith('.')) {
            val name = cls.removePrefix(".")
            return name.isNotEmpty() && name.matches(CLASS)
        }
        return cls.matches(CLASS) && cls.startsWith(pkg)
    }

    /** `com.app/.Svc` and `com.app/com.app.Svc` become the same string. */
    fun normalise(entry: String): String {
        val slash = entry.indexOf('/')
        if (slash <= 0) return entry
        val pkg = entry.substring(0, slash)
        val cls = entry.substring(slash + 1)
        val full = if (cls.startsWith('.')) pkg + cls else cls
        return "$pkg/$full"
    }

    /** True when two spellings name the same service. */
    fun sameComponent(a: String, b: String): Boolean = normalise(a) == normalise(b)

    /**
     * Every entry as written, including ones [isWellFormed] would reject.
     *
     * This is what gets written back. [parse] is the strict view used for comparing
     * and for display; using it to rebuild the value would delete any entry it did
     * not recognise — and an unrecognised entry is another app's accessibility
     * service, silently switched off by a repair that was only asked to add one.
     * Only genuinely empty pieces are dropped, since those are the artefact of a
     * trailing separator rather than a service.
     */
    fun entries(current: String?): List<String> {
        if (current.isNullOrBlank()) return emptyList()
        return current.split(SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * Adds [service] to [current] without disturbing anything already there.
     *
     * The order is preserved and unrecognised entries are written back verbatim,
     * because the accessibility framework stores what the user's Settings wrote and
     * rewriting someone else's entry — or dropping it — is a change nobody asked for.
     */
    fun append(current: String?, add: String): String {
        val existing = entries(current)
        if (existing.any { sameComponent(it, add) }) {
            return existing.joinToString(SEPARATOR)
        }
        return (existing + add).joinToString(SEPARATOR)
    }

    /** True when [append] would actually add something. */
    fun appendChanged(current: String?, add: String): Boolean =
        entries(current).none { sameComponent(it, add) }

    /** Removes [service] from [current], keeping every other entry verbatim. */
    fun remove(current: String?, remove: String): String {
        val existing = entries(current)
        return existing.filterNot { sameComponent(it, remove) }.joinToString(SEPARATOR)
    }

    /**
     * True when the `accessibility_enabled` flag should be written.
     *
     * Appending is how a service is switched on, so the flag must be written with
     * it — but only when it would do something. Re-writing `1` while it is already
     * `1` re-binds every enabled service on some builds, which drops the live
     * service the user is relying on.
     */
    fun shouldSetEnabledFlag(currentFlag: String?, changed: Boolean): Boolean =
        currentFlag?.trim() != "1" || changed

    /** True when [service] is already in [current], in either spelling. */
    fun contains(current: String?, service: String): Boolean =
        parse(current).any { sameComponent(it, service) }

    /**
     * The shell command that enables a service.
     *
     * Both writes are needed: the list alone does nothing unless accessibility is
     * switched on, and switching it on with an empty list does nothing either.
     * They are sent as one command so a failure cannot half-apply them.
     */
    fun enableCommand(flattenedList: String): String =
        "settings put secure $SETTING ${quote(flattenedList)} && settings put secure $ENABLED 1"

    /**
     * The shell command for a list that may be empty.
     *
     * `settings put secure <key> <value>` splits its arguments on whitespace, so an
     * empty list becomes `settings put secure <key>` — a usage error, not a write.
     * Disabling the last enabled service produces exactly that, and the service
     * stayed on while the caller was told it had been removed. Quoting the empty
     * value makes it a real empty string, which is what Android's own Settings writes.
     */
    fun disableCommand(flattenedList: String): String =
        "settings put secure $SETTING " + quote(flattenedList)

    /** A shell-safe value: quoted only when it would otherwise become no argument. */
    fun quote(value: String): String = if (value.isEmpty()) "''" else value

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
    private val CLASS = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.$][A-Za-z0-9_$]+)*")
}
