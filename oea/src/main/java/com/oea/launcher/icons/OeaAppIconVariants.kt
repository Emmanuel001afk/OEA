package com.oea.launcher.icons

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.oea.launcher.data.OeaDataStore

/**
 * OEA's own home-screen icon, and the identities it can be transformed into.
 *
 * Why this needs its own mechanism, when third-party icons already have a
 * picker: an app cannot change its launcher icon by replacing a bitmap. Android
 * caches home-screen icons and only re-reads them when a component's enabled
 * state changes. So each identity is a real `<activity-alias>` in the manifest
 * carrying its own adaptive icon, and "changing the icon" means enabling one
 * alias and disabling the rest.
 *
 * Two rules shape everything here:
 *
 *  1. Home keeps its own launcher filter. If every alias ends up disabled — an
 *     update, a restore, an aggressive launcher — OEA still has an icon.
 *  2. Never leave two aliases enabled. Two enabled aliases are two OEA icons on
 *     the home screen, which looks like a bug and is worse than the wrong icon.
 *
 * The choosing side ([resolve], [componentsToDisable]) is pure: it takes names
 * and returns names, so it is unit-tested on the JVM. Only [apply] touches the
 * PackageManager.
 */
object OeaAppIconVariants {

    /** The identity OEA ships with; also the fallback whenever a choice is unreadable. */
    const val DEFAULT = "ocean"

    /**
     * One identity the user can pick.
     *
     * @param alias simple class name of the manifest alias; null for the default,
     *   which lives on Home's own launcher filter and therefore needs no alias.
     * @param form the silhouette, shown in the picker.
     * @param colour the palette, shown in the picker.
     */
    data class Variant(
        val id: String,
        val label: String,
        val alias: String?,
        val form: String,
        val colour: String,
        val note: String,
    )

    /**
     * The shipped set, in the order the picker shows it. Ordered so the first
     * row is the default and the rest run from closest to furthest away from it.
     */
    val ALL: List<Variant> = listOf(
        Variant("ocean", "Ocean", null, "squircle", "ocean", "The OEA default: deep ocean blue in a squircle."),
        Variant("midnight", "Midnight", "OeaIconAliasMidnight", "squircle", "mono", "Monochrome squircle, for a quiet home screen."),
        Variant("cyan", "Cyan", "OeaIconAliasCyan", "circle", "ocean", "Ocean blue in a round form."),
        Variant("sunset", "Sunset", "OeaIconAliasSunset", "squircle", "sunset", "Warm sunset."),
        Variant("sunset_drop", "Sunset Teardrop", "OeaIconAliasSunsetDrop", "teardrop", "sunset", "Sunset in a teardrop form."),
        Variant("forest", "Forest", "OeaIconAliasForest", "hexagon", "forest", "Deep green, hexagonal."),
        Variant("ember", "Ember", "OeaIconAliasEmber", "teardrop", "ember", "Ember orange."),
        Variant("violet", "Violet", "OeaIconAliasViolet", "shield", "violet", "Violet in a shield form."),
        Variant("paper", "Paper", "OeaIconAliasPaper", "tile", "paper", "Light, for bright screens."),
        Variant("ink", "Ink", "OeaIconAliasInk", "tile", "mono", "Ink-dark tile, single colour."),
    )

    private val BY_ID = ALL.associateBy { it.id }

    /**
     * The palette behind one variant, from the same list the per-app picker uses.
     *
     * OEA's own icon and every app's icon are painted from one definition of a
     * palette, so "Sunset" means the same two colours wherever it appears and a
     * palette can never be corrected in one place and left wrong in the other.
     */
    fun paletteOf(variant: Variant): OeaIconStyles.Colour? =
        OeaIconStyles.COLOURS.firstOrNull { it.id == variant.colour }

    /** The identity for [id], or the default when the id is unknown or absent. */
    fun resolve(id: String?): Variant = BY_ID[id] ?: BY_ID.getValue(DEFAULT)

    /**
     * The aliases that must be disabled for [chosen] to be the only OEA icon.
     *
     * Run over [ALL] rather than trusting the manifest, so an alias added later
     * cannot quietly keep OEA showing twice. The chosen variant's own alias is
     * never in the result: disabling the thing you just enabled is how a
     * home screen ends up with no icon.
     */
    fun componentsToDisable(chosen: Variant): List<String> =
        ALL.filter { it.id != chosen.id }.mapNotNull { it.alias }

    /**
     * Makes [id] OEA's icon on the home screen.
     *
     * Returns the variant actually applied — the default when the request could
     * not be carried out — so the caller can persist and report the truth rather
     * than the intention.
     */
    fun apply(context: Context, id: String?): Variant {
        val chosen = resolve(id)
        val pm = context.packageManager
        val pkg = context.packageName

        // The default lives on Home's own launcher entry with no alias to touch:
        // turning every alias off restores it. This path cannot fail halfway and
        // leave OEA without an icon, which is why it is also the fallback.
        if (chosen.alias == null) {
            componentsToDisable(chosen).forEach { disable(pm, pkg, it) }
            OeaDataStore.get(context).setAppIconVariant(chosen.id)
            return chosen
        }

        // Enable before disabling. The brief overlap shows two icons for an
        // instant; the reverse order shows none, which is the worse failure.
        val enabled = setState(pm, pkg, chosen.alias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        if (!enabled) {
            // The alias is missing (a trimmed build, a stripped manifest). Leave
            // whatever is live alone rather than disabling icons for nothing.
            return resolve(OeaDataStore.get(context).appIconVariant())
        }
        componentsToDisable(chosen).forEach { disable(pm, pkg, it) }
        OeaDataStore.get(context).setAppIconVariant(chosen.id)
        return chosen
    }

    /**
     * Re-applies the stored choice. Called when OEA starts, because an app update
     * or a device restore can reset component state to the manifest values, and
     * the user would otherwise silently get their old icon back.
     */
    fun repair(context: Context) {
        val wanted = OeaDataStore.get(context).appIconVariant() ?: return
        // The stored default needs no repair: any live alias was already turned
        // off by apply(), and OEA's own entry is always there.
        if (wanted == DEFAULT) return
        val variant = resolve(wanted)
        if (variant.alias == null) return
        val state = runCatching {
            context.packageManager.getComponentEnabledSetting(
                ComponentName(context.packageName, "${context.packageName}.${variant.alias}")
            )
        }.getOrNull() ?: return
        // An alias that is merely DEFAULT is still disabled - the manifest ships
        // them that way - so only an explicitly ENABLED alias needs no repair.
        if (state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) apply(context, wanted)
    }

    private fun disable(pm: PackageManager, pkg: String, alias: String) {
        setState(pm, pkg, alias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
    }

    private fun setState(pm: PackageManager, pkg: String, alias: String, state: Int): Boolean =
        runCatching {
            val component = ComponentName(pkg, "$pkg.$alias")
            if (pm.getComponentEnabledSetting(component) == state) return true
            pm.setComponentEnabledSetting(
                component,
                state,
                PackageManager.DONT_KILL_APP,
            )
        }.isSuccess
}
