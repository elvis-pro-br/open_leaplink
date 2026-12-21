package com.leaplink.app.transport.usb

import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbGadgetCatalogTest {

    @Test fun `a phone in accessory mode is android auto`() {
        val gadget = UsbGadgetCatalog.find(UsbConstants.GOOGLE_VID, UsbConstants.ACC_PID)
        assertEquals(ProtocolKind.ANDROID_AUTO, gadget?.protocol)
    }

    @Test fun `any apple product matches, not a list of PIDs`() {
        // A Apple troca de PID por modelo e por estado; uma lista de PIDs
        // envelheceria a cada iPhone novo.
        for (pid in listOf(0x12A8, 0x12AB, 0x1402, 0xFFFF)) {
            assertEquals(
                "0x${pid.toString(16)} deveria casar pelo fabricante",
                ProtocolKind.CARPLAY,
                UsbGadgetCatalog.find(CarPlayUsbGadget.APPLE_VENDOR_ID, pid)?.protocol,
            )
        }
    }

    @Test fun `the adapter identities belong to carlinkit`() {
        assertEquals(
            ProtocolKind.CARLINKIT,
            UsbGadgetCatalog.find(
                CarlinkitUsbGadget.VENDOR_ID, CarlinkitUsbGadget.PRODUCT_ID_PRIMARY,
            )?.protocol,
        )
        assertEquals(
            ProtocolKind.CARLINKIT,
            UsbGadgetCatalog.find(
                CarlinkitUsbGadget.VENDOR_ID_ALT_SKU, CarlinkitUsbGadget.PRODUCT_ID_ALT_SKU,
            )?.protocol,
        )
    }

    @Test fun `an unknown device is not claimed by any protocol`() {
        // Um celular desconhecido tem de seguir alcancavel pela sondagem AOA,
        // e e isso que o null garante — quem chama trata como ANDROID_AUTO.
        assertNull(UsbGadgetCatalog.find(0x04E8, 0x6860))
        assertFalse(UsbGadgetCatalog.isForeignToAndroidAuto(0x04E8, 0x6860))
    }

    @Test fun `iphones and adapters are foreign to the AOA probe`() {
        // Insistir neles custa 15s de recuo por tentativa.
        assertTrue(UsbGadgetCatalog.isForeignToAndroidAuto(CarPlayUsbGadget.APPLE_VENDOR_ID, 0x12A8))
        assertTrue(
            UsbGadgetCatalog.isForeignToAndroidAuto(
                CarlinkitUsbGadget.VENDOR_ID, CarlinkitUsbGadget.PRODUCT_ID_VARIANT,
            )
        )
        assertFalse(
            UsbGadgetCatalog.isForeignToAndroidAuto(UsbConstants.GOOGLE_VID, UsbConstants.ACC_PID)
        )
    }

    @Test fun `carplay is the iphone and the dongle is carlinkit`() {
        // CarPlay pelo dongle é a aba Carlinkit, não a do CarPlay nativo.
        val carPlay = UsbGadgetCatalog.forProtocol(ProtocolKind.CARPLAY)
        assertTrue(carPlay.any { it.matches(CarPlayUsbGadget.APPLE_VENDOR_ID, 0x12A8) })
        assertFalse(
            carPlay.any {
                it.matches(CarlinkitUsbGadget.VENDOR_ID, CarlinkitUsbGadget.PRODUCT_ID_PRIMARY)
            }
        )
    }

    @Test fun `carlinkit accepts the adapters and not the iphone`() {
        // O iPhone direto nao fala o protocolo do adaptador.
        val carlinkit = UsbGadgetCatalog.forProtocol(ProtocolKind.CARLINKIT)
        assertTrue(
            carlinkit.any {
                it.matches(CarlinkitUsbGadget.VENDOR_ID, CarlinkitUsbGadget.PRODUCT_ID_PRIMARY)
            }
        )
        assertFalse(carlinkit.any { it.matches(CarPlayUsbGadget.APPLE_VENDOR_ID, 0x12A8) })
    }

    @Test fun `entries with a product id are tried before vendor wildcards`() {
        // Um PID Apple especifico, se um dia for preciso, tem de ganhar da
        // entrada curinga sem reordenar o catalogo na mao.
        val firstWildcard = UsbGadgetCatalog.ALL.indexOfFirst { it.productId == null }
        val lastSpecific = UsbGadgetCatalog.ALL.indexOfLast { it.productId != null }
        assertTrue(lastSpecific < firstWildcard)
    }

    @Test fun `the key reads as the usb identity`() {
        assertEquals(
            "1314:1520",
            UsbGadgetCatalog.find(
                CarlinkitUsbGadget.VENDOR_ID, CarlinkitUsbGadget.PRODUCT_ID_PRIMARY,
            )?.key,
        )
        assertEquals("05AC:*", UsbGadgetCatalog.find(CarPlayUsbGadget.APPLE_VENDOR_ID, 1)?.key)
    }

    @Test fun `the adapter is recognized by its descriptor strings too`() {
        // VID/PID do adaptador sao configuraveis; as strings confirmam.
        assertTrue(
            CarlinkitUsbGadget.looksLikeAdapterDescriptor(
                CarlinkitUsbGadget.DEFAULT_MANUFACTURER, "qualquer coisa",
            )
        )
        assertTrue(
            CarlinkitUsbGadget.looksLikeAdapterDescriptor(null, CarlinkitUsbGadget.DEFAULT_PRODUCT)
        )
        assertFalse(CarlinkitUsbGadget.looksLikeAdapterDescriptor("SAMSUNG", "SAMSUNG_Android"))
        assertFalse(CarlinkitUsbGadget.looksLikeAdapterDescriptor(null, null))
    }
}
