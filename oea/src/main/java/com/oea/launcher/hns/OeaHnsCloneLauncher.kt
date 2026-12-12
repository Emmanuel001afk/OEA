package com.oea.launcher.hns

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.oea.launcher.fault.OeaFaultShield

/** Direct Android launching for genuine installed clone packages. */
internal object OeaHnsCloneLauncher {
    const val SECRET_CATEGORY = OeaAxmlPatcher.SECRET_CLONE_CATEGORY

    fun open(context: Context, record: OeaHnsStore.CloneRecord) {
        val reconciled = OeaHnsCloneInstall.reconcile(context, record)
        if (!reconciled.installed) {
            OeaHnsCloneInstall.request(context, reconciled)
            return
        }
        val launch = launchIntent(context, reconciled)
        if (launch != null && runCatching { context.startActivity(launch) }
                .onFailure { OeaFaultShield.note("hns.clone.launch", it) }.isSuccess
        ) {
            OeaHnsStore.touchOpened(context, reconciled.id)
            return
        }
        // A pre-separation Secret clone may have a disabled LAUNCHER component.
        // Rebuilding gives it SECRET_CATEGORY instead of exposing or stranding it.
        OeaHnsCloneInstall.request(context, reconciled, forceRebuild = reconciled.installed)
    }

    /**
     * Resolves the installed package itself, never its source app or Pocket.
     * The expected package is derived even on first install, before the store row
     * has been updated, so post-install verification can prove it is launchable.
     */
    fun launchIntent(context: Context, record: OeaHnsStore.CloneRecord): Intent? {
        val packageName = OeaHnsCloneInstall.clonePackageOf(record)
        if (!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return null
        val category = if (record.secret) SECRET_CATEGORY else Intent.CATEGORY_LAUNCHER
        val query = Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(packageName)
        val resolved = queryCloneActivities(context, query)
        val chosen = resolved.firstOrNull {
            it.activityInfo.enabled && it.activityInfo.applicationInfo?.enabled != false
        } ?: resolved.firstOrNull() ?: return null
        val component = ComponentName(packageName, chosen.activityInfo.name)
        if (!chosen.activityInfo.enabled) {
            // Older builds disabled components merely to hide them from OEA.
            // Re-enable safely: Secret clones now use SECRET_CATEGORY instead of
            // LAUNCHER, and OeaAppModel filters normal clones from OEA's drawer.
            val enabled = runCatching {
                context.packageManager.setComponentEnabledSetting(
                    component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
                )
                val info = context.packageManager.getActivityInfo(component, 0)
                info.enabled && info.applicationInfo?.enabled != false
            }.getOrDefault(false)
            if (!enabled) return null
        }
        return Intent(Intent.ACTION_MAIN).addCategory(category).setComponent(component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    private fun queryCloneActivities(context: Context, intent: Intent): List<android.content.pm.ResolveInfo> {
        val flags = PackageManager.MATCH_ALL or PackageManager.MATCH_DISABLED_COMPONENTS
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION") context.packageManager.queryIntentActivities(intent, flags)
            }
        }.getOrDefault(emptyList())
    }

    fun companionHint(packageName: String): String? =
        if (packageName.contains("whatsapp", ignoreCase = true)) {
            "WhatsApp clone: register a different phone number for an independent account, or use " +
                "WhatsApp's ‘Link as companion device’ flow when that build offers it. Keep a backup: " +
                "WhatsApp or Play Integrity can reject a re-signed package even when Android installs it correctly."
        } else null

    fun signInNote(packageName: String): String? {
        val pkg = packageName.lowercase()
        return if (pkg.contains("google") || pkg.contains("gmail") || pkg.contains("youtube")) {
            "Google one-tap sign-in checks the original developer certificate. This independently " +
                "installed clone is signed by OEA, so use email/password or browser sign-in where the app offers it."
        } else null
    }
}
