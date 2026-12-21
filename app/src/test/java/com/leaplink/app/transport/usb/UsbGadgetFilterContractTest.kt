package com.leaplink.app.transport.usb

import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * O catálogo de identidades USB e o filtro XML dizem a mesma coisa.
 *
 * São duas listas dos mesmos números em dois formatos — Kotlin em hexadecimal
 * e recurso Android em decimal. Nada quebra visivelmente quando uma é editada
 * sem a outra: o app só deixa de ser oferecido ao plugar (ou passa a ser
 * oferecido para um aparelho que não sabe atender), e nenhum teste de
 * comportamento pegaria isso.
 *
 * Verifica também que o filtro dos protocolos novos continua **desligado**:
 * um filtro de attach ligado faz a central abrir o LeapLink ao plugar, e com
 * os motores desligados isso seria tirar da tela o que o usuário estava vendo
 * para mostrar um app que não tem o que fazer com o aparelho.
 */
class UsbGadgetFilterContractTest {

    private val filter by lazy {
        projectFile("app/src/main/res/xml/usb_device_filter_protocols.xml").readText()
    }

    @Test fun `every carplay and carlinkit identity is in the protocol filter`() {
        val expected = (
            UsbGadgetCatalog.forProtocol(ProtocolKind.CARPLAY) +
                UsbGadgetCatalog.forProtocol(ProtocolKind.CARLINKIT)
            ).distinct()
        for (gadget in expected) {
            assertTrue(
                "falta vendor-id=\"${gadget.vendorId}\" (${gadget.key}) no filtro",
                filter.contains("vendor-id=\"${gadget.vendorId}\""),
            )
            gadget.productId?.let { pid ->
                assertTrue(
                    "falta product-id=\"$pid\" (${gadget.key}) no filtro",
                    filter.contains("product-id=\"$pid\""),
                )
            }
        }
    }

    @Test fun `the apple entry carries no product id`() {
        // Uma lista de PIDs Apple envelheceria a cada iPhone novo.
        assertTrue(
            filter.contains("<usb-device vendor-id=\"${CarPlayUsbGadget.APPLE_VENDOR_ID}\" />"),
        )
    }

    @Test fun `the protocol filter is not wired into the manifest yet`() {
        val manifest = projectFile("app/src/main/AndroidManifest.xml").readText()
        assertFalse(
            "ligar este filtro antes do motor faria a central abrir o app ao " +
                "plugar um iPhone, sem ter o que fazer com ele",
            manifest.contains("usb_device_filter_protocols"),
        )
    }

    @Test fun `the android auto filter stays wired`() {
        val manifest = projectFile("app/src/main/AndroidManifest.xml").readText()
        assertTrue(
            "o filtro do Android Auto é o que abre o app ao plugar o celular",
            manifest.contains("@xml/usb_device_filter"),
        )
    }

    private fun projectFile(path: String): File {
        var dir = File(System.getProperty("user.dir") ?: error("user.dir unavailable"))
        repeat(8) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate $path from ${System.getProperty("user.dir")}")
    }
}
