package com.leaplink.app.session

import org.junit.Assert.*
import org.junit.Test

class RenderRectStabilityTest {
    @Test fun firstWindowMeasureDoesNotBeatTheLaterSystemInsets() {
        val area = RenderRectStability()
        area.update(2560, 1440, 200, "bars", 0)
        assertFalse(area.settled(29, 300))
        area.update(2560, 1182, 200, "bars", 30)
        assertFalse(area.settled(329, 300))
        assertTrue(area.settled(330, 300))
    }

    @Test fun repeatingTheSameMeasurementDoesNotRestartTheWait() {
        val area = RenderRectStability()
        area.update(2560, 1182, 200, "bars", 10)
        repeat(5) { area.update(2560, 1182, 200, "bars", 60L + it * 50) }
        assertTrue(area.settled(310, 300))
    }

    @Test fun zeroOrDestroyedGeometryCannotBeReusedAsReady() {
        val area = RenderRectStability()
        assertFalse(area.settled(5_000, 300))
        area.update(2560, 1182, 200, "bars", 0)
        assertTrue(area.settled(300, 300))
        area.update(0, 0, 200, "bars", 500)
        assertFalse(area.settled(800, 300))
        area.update(2560, 1182, 200, "bars", 900)
        assertFalse(area.settled(1_000, 300))
    }

    @Test fun modeAndDensityChangesRequireAStableMeasurementAgain() {
        val area = RenderRectStability()
        area.update(2560, 1182, 200, "bars", 0)
        area.update(2560, 1182, 200, "full", 500)
        assertFalse(area.settled(799, 300))
        assertTrue(area.settled(800, 300))
        area.update(2560, 1182, 220, "full", 900)
        assertFalse(area.settled(1_000, 300))
    }
}
