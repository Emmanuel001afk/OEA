package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OeaVipVideoGeometryTest {
    @Test
    fun zeroDimensionTeardownCannotProduceNaNOrCrashPostedSizing() {
        OeaVipStore.Aspect.values().forEach { aspect ->
            assertNull(oeaVipVideoSize(1080, 1920, 0, 720, aspect))
            assertNull(oeaVipVideoSize(1080, 1920, 1280, 0, aspect))
            assertNull(oeaVipVideoSize(0, 1920, 1280, 720, aspect))
            assertNull(oeaVipVideoSize(1080, -1, 1280, 720, aspect))
        }
    }

    @Test
    fun fitFillStretchAndForcedAspectsKeepTheirGeometry() {
        assertEquals(
            OeaVipVideoSize(1080, 608),
            oeaVipVideoSize(1080, 1920, 1280, 720, OeaVipStore.Aspect.FIT)
        )
        assertEquals(
            OeaVipVideoSize(3413, 1920),
            oeaVipVideoSize(1080, 1920, 1280, 720, OeaVipStore.Aspect.FILL)
        )
        assertEquals(
            OeaVipVideoSize(1080, 1920),
            oeaVipVideoSize(1080, 1920, 1280, 720, OeaVipStore.Aspect.STRETCH)
        )
        assertEquals(
            OeaVipVideoSize(1080, 608),
            oeaVipVideoSize(1080, 1920, 100, 100, OeaVipStore.Aspect.SIXTEEN_NINE)
        )
        assertEquals(
            OeaVipVideoSize(1080, 810),
            oeaVipVideoSize(1080, 1920, 100, 100, OeaVipStore.Aspect.FOUR_THREE)
        )
    }

    @Test
    fun outOfRangeOrCollapsedRoundedGeometryFailsClosed() {
        assertNull(
            oeaVipVideoSize(Int.MAX_VALUE, Int.MAX_VALUE, 1, Int.MAX_VALUE, OeaVipStore.Aspect.FILL)
        )
        assertNull(oeaVipVideoSize(1, 1, 3, 100, OeaVipStore.Aspect.FIT))
    }
}
