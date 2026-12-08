package com.oea.launcher.icons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules for per-app looks. All of them are plain Kotlin on purpose: what a
 * saved look means, and how a half-saved or hand-edited one degrades, are the
 * parts that go wrong in the field, and they are testable without Android.
 */
class OeaIconStylesTest {

    @Test
    fun `the default look changes nothing`() {
        val look = OeaIconStyles.Look.DEFAULT
        assertTrue(look.isDefault)
        assertNull(look.encode())
        assertNull(look.formOrNull())
        assertNull(look.colourOrNull())
        // An app with no look must render exactly as it did before this existed.
        assertEquals("squircle", OeaIconStyles.shapeFor(look, "squircle"))
    }

    @Test
    fun `a look round-trips through its stored form`() {
        val look = OeaIconStyles.Look("circle", "sunset")
        assertEquals("circle|sunset", look.encode())
        assertEquals(look, OeaIconStyles.decode(look.encode()))
    }

    @Test
    fun `a form alone keeps the app's own colours`() {
        val look = OeaIconStyles.decode("teardrop|")
        assertEquals("teardrop", look.formOrNull())
        assertNull(look.colourOrNull())
        assertFalse(look.isDefault)
    }

    @Test
    fun `a colour alone keeps the global shape`() {
        val look = OeaIconStyles.decode("|ocean")
        assertNull(look.formOrNull())
        assertEquals("ocean", look.colourOrNull()?.id)
        assertEquals("leaf", OeaIconStyles.shapeFor(look, "leaf"))
    }

    @Test
    fun `unreadable saves degrade to the default look, never to a hole`() {
        // A hand-edited preference, a palette dropped in a later version, or a
        // value written by a build that had more options must not produce an icon
        // that draws nothing.
        // "circle|vanished_palette" is deliberately NOT here: a removed palette
        // keeps the form that is still valid, which has its own test below. Listing
        // it here was my error, and CI caught the contradiction between the two.
        listOf(null, "", "|", "nonsense", "nonsense|nonsense", "  |  ", "circle circle|", "||")
            .forEach { raw ->
                val look = OeaIconStyles.decode(raw)
                assertNull("unexpected form for '$raw'", look.formOrNull())
                assertNull("unexpected colour for '$raw'", look.colourOrNull())
            }
    }

    @Test
    fun `an empty half does not invalidate the other half`() {
        // "|sunset" and "circle|" are both legitimate; only the missing half
        // falls back. Losing the colour because the form was blank would be a
        // silent, hard-to-explain revert.
        assertEquals("sunset", OeaIconStyles.decode("|sunset").colourOrNull()?.id)
        assertEquals("circle", OeaIconStyles.decode("circle|").formOrNull())
    }

    @Test
    fun `a removed palette leaves the rest of the look applied`() {
        val look = OeaIconStyles.decode("circle|recalled_palette")
        assertEquals("circle", look.formOrNull())
        assertNull(look.colourOrNull())
        assertFalse(look.isDefault)
    }

    @Test
    fun `every offered form resolves to a shape the renderer knows`() {
        // The renderer's shape ids; a form offered in the picker that the renderer
        // does not draw would silently fall back to the device mask.
        val rendered = setOf(
            "circle", "squircle", "rounded", "teardrop", "hexagon", "square",
            "dotted", "barrel", "leaf", "system",
        )
        OeaIconStyles.FORMS.filter { !it.isDefault }.forEach { form ->
            assertTrue("picker offers '$form.id' but the renderer has no such shape", form.id in rendered)
        }
    }

    @Test
    fun `forms and colours are offered with unique ids and labels`() {
        val formIds = OeaIconStyles.FORMS.mapNotNull { it.id }
        assertEquals(formIds.size, formIds.toSet().size)
        val colourIds = OeaIconStyles.COLOURS.mapNotNull { it.id }
        assertEquals(colourIds.size, colourIds.toSet().size)
        OeaIconStyles.FORMS.forEach { assertTrue(it.label.isNotBlank()) }
        OeaIconStyles.COLOURS.forEach { assertTrue(it.label.isNotBlank()) }
    }

    @Test
    fun `the first option of each list is the do-nothing option`() {
        // The picker shows these in order, so the safe default has to be first:
        // an app is one tap from its old look, and a mis-tap cannot cost anything.
        assertTrue(OeaIconStyles.FORMS.first().isDefault)
        assertTrue(OeaIconStyles.COLOURS.first().isDefault)
        assertEquals(1, OeaIconStyles.FORMS.count { it.isDefault })
        assertEquals(1, OeaIconStyles.COLOURS.count { it.isDefault })
    }

    @Test
    fun `a palette is always a readable pair`() {
        // A colour needs both halves: a field and a foreground that is not the
        // same as it, or the icon is a solid block.
        OeaIconStyles.COLOURS.filter { !it.isDefault }.forEach { colour ->
            assertTrue("${colour.id} field is transparent", colour.bg ushr 24 != 0)
            assertTrue("${colour.id} foreground is transparent", colour.fg ushr 24 != 0)
            assertTrue("${colour.id} field and foreground are identical", colour.bg != colour.fg)
        }
    }

    @Test
    fun `the effective look reports what is actually drawn`() {
        // The picker highlights from this, so it must not claim a shape that the
        // renderer would override, nor hide a saved colour behind the default.
        assertEquals(
            OeaIconStyles.Look("squircle", "ocean"),
            OeaIconStyles.effective(OeaIconStyles.Look(null, "ocean"), "squircle"),
        )
        assertEquals(
            OeaIconStyles.Look("circle", null),
            OeaIconStyles.effective(OeaIconStyles.Look("circle", null), "squircle"),
        )
    }

    @Test
    fun `the summary names both halves in words`() {
        val summary = OeaIconStyles.Look("circle", "sunset").summary()
        assertTrue(summary.contains("Circle"))
        assertTrue(summary.contains("Sunset"))
    }
}
