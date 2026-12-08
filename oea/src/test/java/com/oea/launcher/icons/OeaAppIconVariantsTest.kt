package com.oea.launcher.icons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that matter for OEA's own icon are all in plain Kotlin: which
 * identity a stored choice means, and which aliases have to be off for it to be
 * the only OEA icon. Component state itself needs a PackageManager, so it is
 * kept out of here on purpose.
 */
class OeaAppIconVariantsTest {

    @Test
    fun `the shipped default is the variant with no alias`() {
        val default = OeaAppIconVariants.resolve(OeaAppIconVariants.DEFAULT)
        assertEquals("ocean", default.id)
        // No alias means it rides Home's own launcher filter, so OEA can never
        // end up with zero icons even if every alias is disabled.
        assertNull(default.alias)
    }

    @Test
    fun `exactly one variant has no alias`() {
        assertEquals(1, OeaAppIconVariants.ALL.count { it.alias == null })
    }

    @Test
    fun `variants offer both a range of forms and a range of colours`() {
        val forms = OeaAppIconVariants.ALL.map { it.form }.toSet()
        val colours = OeaAppIconVariants.ALL.map { it.colour }.toSet()
        // A single form or a single colour would not be "different forms, colours
        // and so on" - it would be a rename.
        assertTrue("expected several forms, got $forms", forms.size >= 4)
        assertTrue("expected several colours, got $colours", colours.size >= 4)
    }

    @Test
    fun `variant ids are unique`() {
        val ids = OeaAppIconVariants.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `alias names are unique and never repeated`() {
        val aliases = OeaAppIconVariants.ALL.mapNotNull { it.alias }
        assertEquals(aliases.size, aliases.toSet().size)
        assertTrue(aliases.isNotEmpty())
    }

    @Test
    fun `every alias is a distinct manifest class name`() {
        // setComponentEnabledSetting takes a class name; a duplicate or empty
        // one would silently target the wrong component.
        OeaAppIconVariants.ALL.mapNotNull { it.alias }.forEach { alias ->
            assertTrue("alias must be a bare class name: $alias", alias.matches(Regex("[A-Za-z][A-Za-z0-9_]*")))
        }
    }

    @Test
    fun `unknown or missing choices fall back to the default`() {
        assertEquals("ocean", OeaAppIconVariants.resolve(null).id)
        assertEquals("ocean", OeaAppIconVariants.resolve("").id)
        assertEquals("ocean", OeaAppIconVariants.resolve("nonsense").id)
        // The stored id from a version that shipped a variant since removed.
        assertEquals("ocean", OeaAppIconVariants.resolve("recalled_variant").id)
    }

    @Test
    fun `resolve returns the requested variant when it exists`() {
        OeaAppIconVariants.ALL.forEach { variant ->
            assertEquals(variant.id, OeaAppIconVariants.resolve(variant.id).id)
        }
    }

    @Test
    fun `choosing an aliased variant disables every other alias`() {
        val sunset = OeaAppIconVariants.resolve("sunset")
        val disabled = OeaAppIconVariants.componentsToDisable(sunset)
        val allAliases = OeaAppIconVariants.ALL.mapNotNull { it.alias }
        assertEquals(allAliases.size - 1, disabled.size)
        assertFalse("must not disable the alias being enabled", disabled.contains(sunset.alias))
        assertEquals((allAliases - sunset.alias!!).toSet(), disabled.toSet())
    }

    @Test
    fun `choosing the default disables every alias`() {
        val disabled = OeaAppIconVariants.componentsToDisable(OeaAppIconVariants.resolve("ocean"))
        // Nothing is left enabled but Home's own filter: one icon, always.
        assertEquals(OeaAppIconVariants.ALL.mapNotNull { it.alias }.toSet(), disabled.toSet())
    }

    @Test
    fun `no choice ever leaves the disabled list empty by accident`() {
        // Regression guard: an earlier sketch built this list from "all variants
        // except the chosen one" but compared labels, so two variants sharing a
        // label (both monochrome) kept each other enabled and OEA showed twice.
        OeaAppIconVariants.ALL.forEach { chosen ->
            val disabled = OeaAppIconVariants.componentsToDisable(chosen)
            if (chosen.alias != null) assertTrue(disabled.isNotEmpty())
            assertFalse(disabled.contains(chosen.alias))
        }
    }

    @Test
    fun `variants sharing a colour still disable each other`() {
        // "midnight" and "ink" are both monochrome; "sunset" and "sunset_drop"
        // share the sunset palette. Colour is not identity.
        val midnight = OeaAppIconVariants.resolve("midnight")
        assertTrue(OeaAppIconVariants.componentsToDisable(midnight).contains("OeaIconAliasInk"))
        val sunset = OeaAppIconVariants.resolve("sunset")
        assertTrue(OeaAppIconVariants.componentsToDisable(sunset).contains("OeaIconAliasSunsetDrop"))
    }

    @Test
    fun `every variant carries a description worth reading`() {
        OeaAppIconVariants.ALL.forEach { variant ->
            assertNotEquals("", variant.label.trim())
            assertTrue("${variant.id} has no description", variant.note.trim().length > 10)
        }
        // Labels are shown in full on the launcher and truncated hard there, so a
        // long one is a real defect rather than a style preference.
        OeaAppIconVariants.ALL.forEach { variant ->
            assertTrue("label too long: ${variant.label}", variant.label.length <= 20)
        }
    }
}
