package dev.feiniumusicgo.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLayoutTest {
    @Test fun compensatesFor130DpiWithoutShrinkingTextOrTouchTargets() {
        val density = 130f / 160f
        val layout = requireNotNull(CarLayout.calculate(1920, 765, density, usableHeight = 745))
        val pixelsPerUnit = layout.scale * density
        assertEquals(1000, layout.widthDp)
        assertEquals(1.92f, pixelsPerUnit, 0.001f)
        assertTrue(layout.textSizeSp(11f) * density >= 28f)
        assertTrue(layout.textSizeSp(19f) * density >= 36f)
        assertTrue(48 * pixelsPerUnit >= 92f)
        val withClimateBar = requireNotNull(CarLayout.calculate(1920, 765, density, usableHeight = 593))
        assertTrue(withClimateBar.scale < layout.scale)
        assertTrue(withClimateBar.textSizeSp(11f) * density >= 25f)
    }

    @Test fun enlargesTheWholeInterfaceInsideTheSystemBars() {
        val layout = requireNotNull(CarLayout.calculate(1920, 765, 1f, usableHeight = 593))
        assertTrue(layout.widthDp >= 900)
        assertTrue(48 * layout.scale >= 80)
        assertTrue(layout.textSizeSp(11f) >= 25f)
        assertTrue(layout.textSizeSp(14f) >= 28f)
        assertTrue(layout.textSizeSp(25f) >= 40f)
        assertTrue(338 * layout.scale <= 593.01f)
    }

    @Test fun accountsForAnExistingDensityOverride() {
        val baseline = requireNotNull(CarLayout.calculate(1920, 765, 1f))
        val scaled = requireNotNull(CarLayout.calculate(1920, 765, 1.5f))
        assertEquals(baseline.scale, scaled.scale * 1.5f, 0.001f)
        assertEquals(baseline.textSizeSp(15f), scaled.textSizeSp(15f) * 1.5f, 0.001f)
        assertEquals(1f, requireNotNull(CarLayout.calculate(1920, 765, 2f)).scale, 0f)
    }

    @Test fun adaptsToOtherUltraWideSizesAndSideInsets() {
        val layout = requireNotNull(CarLayout.calculate(1920, 720, 1f, usableWidth = 1770))
        assertEquals(1.77f, layout.scale, 0.001f)
        assertEquals(1000, layout.widthDp)
        assertTrue(requireNotNull(CarLayout.calculate(1600, 640, 1f)).scale > 1f)
    }

    @Test fun skipsPortraitPhonesNarrowWindowsAndOrdinaryLandscapeDisplays() {
        assertNull(CarLayout.calculate(1080, 2400, 3f))
        assertNull(CarLayout.calculate(2520, 1080, 3f))
        assertNull(CarLayout.calculate(840, 350, 1f))
        assertNull(CarLayout.calculate(1920, 1080, 1f))
        assertNull(CarLayout.calculate(1408, 792, 1f, usableHeight = 620))
    }
}
