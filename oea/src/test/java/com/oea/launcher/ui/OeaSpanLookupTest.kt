package com.oea.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The column count a gallery header claims, against the column count the grid has.
 *
 * Why this exists: `miniapp:image` was in the diagnostics log twice with
 *
 *     Item at position 0 requires 3 spans but GridLayoutManager has only 2 spans
 *
 * thrown on the UI thread, so the process restarted every time the columns chip was
 * tapped down from its default of three. The gallery built its span lookup for three
 * columns and `setSpan` changed only the layout manager, so the lookup went on
 * claiming three spans for every header on a two-column grid — and `GridLayoutManager`
 * treats a span larger than the grid as a programming error, not something to clamp.
 *
 * These assertions pin the two halves that have to agree: the lookup's own column
 * count, and the span it reports for a header and for a tile.
 */
class OeaSpanLookupTest {

    private fun lookup(span: Int) = OeaSpanLookup(span).apply {
        headerType = 1
        typeAt = { position -> if (position == 0) 1 else 0 }
    }

    @Test
    fun aHeaderSpansEveryColumnAndATileSpansOne() {
        val lookup = lookup(3)
        assertEquals("a day header must fill the row", 3, lookup.getSpanSize(0))
        assertEquals("a tile must take exactly one column", 1, lookup.getSpanSize(1))
    }

    @Test
    fun changingTheColumnsChangesWhatAHeaderClaims() {
        // This is the fault. Before the fix the lookup kept the count it was built
        // with, so whatever this asserts was wrong for every value but the original.
        val lookup = lookup(3)
        lookup.span = 2
        assertEquals(2, lookup.getSpanSize(0))
        lookup.span = 4
        assertEquals(4, lookup.getSpanSize(0))
        lookup.span = 5
        assertEquals(5, lookup.getSpanSize(0))
    }

    @Test
    fun aHeaderNeverClaimsMoreSpansThanAGridHas() {
        // Even if the two halves disagree — a caller that changes the layout manager
        // directly — what the lookup reports for a grid of N columns must be usable in
        // a grid of N columns. A span larger than the grid is the exact exception that
        // restarted the launcher, so it must be impossible to produce.
        val lookup = lookup(3)
        listOf(1, 2, 3, 4, 5).forEach { columns ->
            val header = lookup.spanSizeFor(0, columns)
            // The contract is "never more than the grid has", and it is stated as a bound
            // rather than an equality because the lookup clamps to its own column count:
            // a lookup built for three answering about a grid of five still says three,
            // which is safe. What is never safe is a span larger than the grid.
            assertTrue(
                "with $columns columns the header claimed $header",
                header in 1..columns
            )
            assertEquals(1, lookup.spanSizeFor(1, columns))
        }
        // And a lookup whose column count is ahead of the grid is clamped down, not
        // passed through - this is the exact case that threw on the phone.
        val stale = lookup(3)
        assertEquals("a 3-column lookup inside a 2-column grid", 2, stale.spanSizeFor(0, 2))
    }

    @Test
    fun aNonPositiveColumnCountIsTreatedAsOne() {
        // GridLayoutManager refuses 0, but the lookup must not be the thing that
        // throws if it ever sees one: coerce rather than crash.
        val lookup = lookup(3)
        assertEquals(1, lookup.spanSizeFor(0, 0))
        lookup.span = 0
        assertEquals(1, lookup.spanSizeFor(0, 0))
    }

    @Test
    fun theSpanIndexCacheIsDroppedWhenTheColumnsChange() {
        // Cached span indices are computed for one column count. Keeping them across a
        // change is what makes a grid lay out tiles in the wrong place after the user
        // picks a different number of columns - the same class of fault, quieter.
        val lookup = lookup(3)
        lookup.headerAt = { position -> if (position == 0) 0 else 0 }
        // Positions after the header come back with the group worked out from the header
        // and the column count; positions with no header fall through to the base class,
        // which is a stub in a JVM unit test, so this only exercises the lookup's own
        // arithmetic. That arithmetic is the part the change touches.
        // Every figure below is the formula worked out by hand rather than copied from
        // what the code returns: group = header + 1 + (position - header - 1) / columns,
        // integer division, with the header its own group. With three columns positions
        // 1 and 2 are the first row and 3 is still the first row's last tile - the row
        // boundary is at 4, because three tiles fit in one row after the header.
        assertEquals("the header is its own first group", 0, lookup.getSpanGroupIndex(0, 3))
        assertEquals(1, lookup.getSpanGroupIndex(1, 3))
        assertEquals(1, lookup.getSpanGroupIndex(3, 3))
        assertEquals(2, lookup.getSpanGroupIndex(4, 3))
        // Two columns move that boundary to 3, which is the whole point: the same tile
        // is in a different row when the grid changes, so a cached index would be wrong.
        assertEquals(1, lookup.getSpanGroupIndex(2, 2))
        assertEquals(2, lookup.getSpanGroupIndex(3, 2))
        // Changing the column count drops the cache; there is no way to read the cache
        // back on the JVM, so the observable part is that the count itself followed.
        lookup.span = 2
        assertEquals(2, lookup.span)
        assertEquals("the header still spans the whole row at the new count", 2, lookup.getSpanSize(0))
    }
}
