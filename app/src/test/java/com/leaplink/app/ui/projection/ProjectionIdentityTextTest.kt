package com.leaplink.app.ui.projection

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.transport.usb.UsbDeviceCandidate
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionIdentityTextTest {

    private fun candidate(name: String) = UsbDeviceCandidate(
        deviceName = "/dev/bus/usb/001/00${name.length}",
        vendorId = 0x04E8,
        productId = 0x6860,
        friendlyName = name,
        isAccessoryMode = false,
    )

    @Test fun anEmptyCableShowsOnlyWhoProjects() {
        // A linha de status logo abaixo ja pede o cabo; repetir a ausencia em
        // duas linhas seguidas so gasta altura.
        assertEquals("", ProjectionIdentityText.gadgetName(emptyList()))
        assertEquals("Android Auto", ProjectionIdentityText.line(ProtocolKind.ANDROID_AUTO, ""))
    }

    @Test fun oneGadgetIsNamedInFull() {
        assertEquals(
            "SAMSUNG_Android",
            ProjectionIdentityText.gadgetName(listOf(candidate("SAMSUNG_Android"))),
        )
        assertEquals(
            "Android Auto · SAMSUNG_Android",
            ProjectionIdentityText.line(ProtocolKind.ANDROID_AUTO, "SAMSUNG_Android"),
        )
    }

    @Test fun severalGadgetsShowTheFirstAndACount() {
        // Tres nomes numa linha de painel de carro nao se leem em movimento, e
        // a lista completa esta logo abaixo.
        assertEquals(
            "SAMSUNG_Android +2",
            ProjectionIdentityText.gadgetName(
                listOf(candidate("SAMSUNG_Android"), candidate("iPhone"), candidate("Auto Box")),
            ),
        )
    }

    @Test fun theLineNamesWhicheverProtocolProjects() {
        // Hoje e sempre Android Auto, mas a linha nao o embute.
        assertEquals("CarPlay · iPhone", ProjectionIdentityText.line(ProtocolKind.CARPLAY, "iPhone"))
        assertEquals("Carlinkit · Auto Box", ProjectionIdentityText.line(ProtocolKind.CARLINKIT, "Auto Box"))
    }
}
