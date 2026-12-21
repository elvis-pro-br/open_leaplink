package com.leaplink.app.carlinkit

import com.leaplink.app.FeatureFlags
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.transport.usb.UsbGadgetCatalog
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * O dongle está no filtro USB ativo exatamente quando o app tem o que fazer com
 * ele: plugar um aparelho do filtro abre o LeapLink.
 */
class CarlinkitUsbFilterContractTest {

    @Test fun `the dongle opens the app only while the probe or the protocol is on`() {
        val filter = projectFile("app/src/main/res/xml/usb_device_filter.xml").readText()
        val wanted = FeatureFlags.CARLINKIT_PROBE || FeatureFlags.PROTOCOL_CARLINKIT
        for (gadget in UsbGadgetCatalog.forProtocol(ProtocolKind.CARLINKIT)) {
            val entry = "vendor-id=\"${gadget.vendorId}\" product-id=\"${gadget.productId}\""
            assertEquals("${gadget.key} no filtro ativo", wanted, filter.contains(entry))
        }
    }

    private fun projectFile(relativePath: String): File {
        val workingDir = File(checkNotNull(System.getProperty("user.dir")))
        return generateSequence(workingDir) { it.parentFile }
            .map { root -> File(root, relativePath) }
            .firstOrNull(File::isFile)
            ?: error("Could not locate $relativePath from $workingDir")
    }
}
