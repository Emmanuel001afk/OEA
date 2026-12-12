package com.oea.launcher.multitask

import android.content.Context
import com.oea.launcher.miniapps.OeaMiniApps
import com.oea.launcher.model.OeaAppInfo
import com.oea.launcher.pocket.PocketStore

/**
 * A Float/Split destination. Phone apps resolve to a Pocket record; OEA's own
 * mini-apps mount their Views directly. Real installed clones are never targets.
 */
data class OeaMultitaskTarget(
    val id: String,
    val kind: Kind,
    val sourcePackage: String,
    val sourceClass: String,
    val displayLabel: String
) {
    enum class Kind { POCKET, OEA_VIEW }
    val pocket: Boolean get() = kind == Kind.POCKET

    companion object {
        private const val POCKET_PREFIX = "pocket:"
        private const val OEA_PREFIX = "oea:"

        fun fromPocket(record: PocketStore.PocketRecord): OeaMultitaskTarget =
            OeaMultitaskTarget(
                id = POCKET_PREFIX + record.id,
                kind = Kind.POCKET,
                sourcePackage = record.sourcePackage,
                sourceClass = record.sourceClass,
                displayLabel = record.displayLabel
            )

        fun fromOea(app: OeaAppInfo): OeaMultitaskTarget =
            OeaMultitaskTarget(
                id = OEA_PREFIX + app.className,
                kind = Kind.OEA_VIEW,
                sourcePackage = app.packageName,
                sourceClass = app.className,
                displayLabel = app.label
            )

        fun resolve(context: Context, id: String): OeaMultitaskTarget? = when {
            id.startsWith(POCKET_PREFIX) -> PocketStore.byId(context, id.removePrefix(POCKET_PREFIX))?.let(::fromPocket)
            id.startsWith(OEA_PREFIX) -> {
                val className = id.removePrefix(OEA_PREFIX)
                OeaMiniApps.all.firstOrNull { it.activity.name == className }?.let { mini ->
                    OeaMultitaskTarget(id, Kind.OEA_VIEW, context.packageName, className, mini.label)
                }
            }
            else -> null
        }
    }
}
