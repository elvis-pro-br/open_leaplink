package com.leaplink.app.transport.usb.carplay.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2NowPlayingTraceTest {
    @Test fun firstMetadataAndRepeatedSnapshotsDoNotSignalTrackChanges() {
        val trace = Iap2NowPlayingTrace()
        var changes = 0
        val first = Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "Faixa A") } }
        assertNull(trace.observe(first, 0) { changes++ })
        assertNull(trace.observe(first, 1) { changes++ })
        // The first incremental artist update is part of the initial metadata.
        trace.observe(Iap2Messages.buildRaw(0x5001) { group(0) { string(12, "Artista A") } }, 2) { changes++ }
        assertEquals(0, changes)
    }

    @Test fun incrementalTrackIdentityChangeSignalsOnceAndNeverLogsTheTitle() {
        val trace = Iap2NowPlayingTrace()
        var changes = 0
        trace.observe(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "Faixa A") } }, 0) { changes++ }
        val next = Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "Faixa B") } }
        val log = trace.observe(next, 1) { changes++ }
        assertEquals("nowplaying item-changed", log)
        assertFalse(requireNotNull(log).contains("Faixa B"))
        assertNull(trace.observe(next, 2) { changes++ })
        assertEquals(1, changes)
    }

    @Test fun coverPositionAndPlaybackStateDoNotRebalanceTheMusicReserve() {
        val trace = Iap2NowPlayingTrace()
        var changes = 0
        trace.observe(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "Faixa A") } }, 0) { changes++ }
        trace.observe(Iap2Messages.buildRaw(0x5001) {
            group(0) { u8(26, 7) }
            group(1) { u8(0, 1); u32(1, 10000) }
        }, 1) { changes++ }
        trace.observe(Iap2Messages.buildRaw(0x5001) { group(1) { u8(0, 2) } }, 2) { changes++ }
        assertEquals(0, changes)
    }

    @Test fun unrelatedMessagesAreIgnored() {
        var changes = 0
        assertNull(Iap2NowPlayingTrace().observe(Iap2Messages.buildRaw(0x5201) {}, 0) { changes++ })
        assertEquals(0, changes)
    }
}
