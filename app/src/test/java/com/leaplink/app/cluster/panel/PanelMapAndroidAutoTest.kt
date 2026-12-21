package com.leaplink.app.cluster.panel

import com.leaplink.app.navigation.ManeuverType
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PanelMapAndroidAutoTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test fun `hevc parameter sets are kept and the IDR is dropped`() {
        // VPS (32), SPS (33), PPS (34) e um IDR_W_RADL (19).
        val vps = bytes(0, 0, 0, 1, 0x40, 0x01, 0xAA)
        val sps = bytes(0, 0, 0, 1, 0x42, 0x01, 0xBB)
        val pps = bytes(0, 0, 1, 0x44, 0x01, 0xCC)
        val idr = bytes(0, 0, 0, 1, 0x26, 0x01, 0xDD, 0xEE)
        val params = PanelMapAndroidAuto.parameterSets(VideoCodec.H265, vps + sps + pps + idr)
        assertArrayEquals(vps + sps + pps, params)
    }

    @Test fun `h264 parameter sets are kept`() {
        val sps = bytes(0, 0, 0, 1, 0x67, 0x42, 0x00)
        val pps = bytes(0, 0, 0, 1, 0x68, 0xCE)
        val idr = bytes(0, 0, 0, 1, 0x65, 0x88)
        assertArrayEquals(sps + pps, PanelMapAndroidAuto.parameterSets(VideoCodec.H264, sps + pps + idr))
    }

    @Test fun `a frame without parameter sets gives nothing`() {
        assertEquals(0, PanelMapAndroidAuto.parameterSets(VideoCodec.H265, bytes(0, 0, 0, 1, 0x02, 0x01, 0x11)).size)
    }

    @Test fun `android auto maneuvers become Neusoft turn codes`() {
        assertEquals(1, PanelManeuvers.neusoftTurn(ManeuverType.TURN_LEFT))
        assertEquals(2, PanelManeuvers.neusoftTurn(ManeuverType.TURN_RIGHT))
        assertEquals(4, PanelManeuvers.neusoftTurn(ManeuverType.KEEP_RIGHT))
        assertEquals(7, PanelManeuvers.neusoftTurn(ManeuverType.U_TURN_LEFT))
        assertEquals(75, PanelManeuvers.neusoftTurn(ManeuverType.ROUNDABOUT_ENTER_AND_EXIT_CCW))
        assertEquals(12, PanelManeuvers.neusoftTurn(ManeuverType.DESTINATION))
        assertEquals(8, PanelManeuvers.neusoftTurn(ManeuverType.STRAIGHT))
    }
}
