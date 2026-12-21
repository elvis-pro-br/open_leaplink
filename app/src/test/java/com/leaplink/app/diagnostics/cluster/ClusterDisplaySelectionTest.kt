package com.leaplink.app.diagnostics.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterDisplaySelectionTest {
    private fun display(id: Int, valid: Boolean = true) =
        ClusterDisplayInfo(id, "d$id", 1920, 720, 160, 0, 2, valid, false, 60f)

    @Test fun `the main display is never chosen`() {
        val result = ClusterDisplaySelection.select(listOf(display(0)), null)
        assertTrue(result is ClusterDisplaySelection.Result.None)
    }

    @Test fun `the main display is not accepted even as a user choice`() {
        val result = ClusterDisplaySelection.select(listOf(display(0), display(2)), 0)
        assertTrue(result is ClusterDisplaySelection.Result.NeedsChoice)
    }

    @Test fun `a single valid secondary display is chosen`() {
        val result = ClusterDisplaySelection.select(listOf(display(0), display(2)), null)
        assertEquals(2, (result as ClusterDisplaySelection.Result.Chosen).id)
    }

    @Test fun `invalid secondary displays are not chosen`() {
        val result = ClusterDisplaySelection.select(listOf(display(0), display(2, valid = false)), null)
        assertTrue(result is ClusterDisplaySelection.Result.None)
    }

    @Test fun `several secondary displays need a choice`() {
        val displays = listOf(display(0), display(2), display(3))
        val result = ClusterDisplaySelection.select(displays, null)
        assertEquals(listOf(2, 3), (result as ClusterDisplaySelection.Result.NeedsChoice).ids)
        assertEquals(3, (ClusterDisplaySelection.select(displays, 3) as ClusterDisplaySelection.Result.Chosen).id)
    }

    @Test fun `flags and states are named`() {
        assertEquals("privado|apresentação", ClusterDisplaySelection.flagNames(0x4 or 0x8))
        assertEquals("nenhum", ClusterDisplaySelection.flagNames(0))
        assertEquals("protegido|outros=0x80", ClusterDisplaySelection.flagNames(0x1 or 0x80))
        assertEquals("ligado", ClusterDisplaySelection.stateName(2))
    }

    @Test fun `opened on the chosen display is only true when both match`() {
        val base = ClusterTestLog.Summary(id = "x", startedAtMs = 0, displayId = 2)
        assertNull(base.openedOnChosenDisplay)
        assertTrue(base.copy(openedDisplayId = 2).openedOnChosenDisplay!!)
        assertFalse(base.copy(openedDisplayId = 0).openedOnChosenDisplay!!)
    }
}
