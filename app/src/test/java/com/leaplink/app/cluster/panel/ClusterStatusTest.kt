package com.leaplink.app.cluster.panel

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.ui.projection.ActiveProjectionInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterStatusTest {
    private fun info(streaming: Boolean) =
        ActiveProjectionInfo("iPhone de Fulano", ProtocolKind.CARPLAY, "CarPlay sem fio", streaming)

    @Test fun `losing the image after streaming is ending, not connecting`() {
        ClusterStatus.publishActive(null)
        ClusterStatus.publishActive(info(streaming = false))
        assertFalse(ClusterStatus.ending.value)
        ClusterStatus.publishActive(info(streaming = true))
        ClusterStatus.publishActive(info(streaming = false))
        assertTrue(ClusterStatus.ending.value)
        ClusterStatus.publishActive(null)
        assertFalse(ClusterStatus.ending.value)
        ClusterStatus.publishActive(info(streaming = false))
        assertFalse(ClusterStatus.ending.value)
    }
}
