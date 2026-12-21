package com.leaplink.app.input

import org.junit.Assert.*
import org.junit.Test

class LeapOsWheelPolicyTest {
    @Test fun copiesFromAllOemRoutesOnlyDispatchOnce() {
        val d = WheelEventDeduplicator()
        assertFalse(d.duplicate(4, "root", 1_000))
        assertTrue(d.duplicate(4, "media", 1_020))
        assertTrue(d.duplicate(4, "binder", 1_025))
        assertFalse(d.duplicate(1, "root", 1_030))
    }
    @Test fun rapidDoublePressesSurviveAndEachDerivedCopyIsPaired() {
        val d = WheelEventDeduplicator()
        assertFalse(d.duplicate(4, "root", 1_000))
        assertFalse(d.duplicate(4, "root", 1_030))
        assertTrue(d.duplicate(4, "media", 1_040))
        assertTrue(d.duplicate(4, "media", 1_045))
        assertFalse(d.duplicate(4, "root", 1_050))
    }
    @Test fun reorderedCallbacksAndExpiredCopiesAreIndependent() {
        val d = WheelEventDeduplicator()
        assertFalse(d.duplicate(7, "binder", 1_000))
        assertTrue(d.duplicate(7, "root", 1_010))
        assertFalse(d.duplicate(7, "media", 1_200))
        d.clear()
        assertFalse(d.duplicate(7, "binder", 1_210))
    }
    @Test fun remappingUsesOemNamespaceAndNeverStealsOemVolume() {
        assertEquals(87, LeapOsWheelPolicy.keyCode(4, emptyMap()))
        assertEquals(88, LeapOsWheelPolicy.keyCode(1, emptyMap()))
        assertEquals(84, LeapOsWheelPolicy.keyCode(8, emptyMap()))
        assertEquals(87, LeapOsWheelPolicy.keyCode(3, mapOf(20_003 to 87)))
        assertEquals(87, LeapOsWheelPolicy.keyCode(4, mapOf(4 to 88)))
        assertNull(LeapOsWheelPolicy.keyCode(2, emptyMap()))
        assertNull(LeapOsWheelPolicy.keyCode(10, mapOf(20_010 to 87)))
        assertNull(LeapOsWheelPolicy.keyCode(0, emptyMap()))
    }
}
