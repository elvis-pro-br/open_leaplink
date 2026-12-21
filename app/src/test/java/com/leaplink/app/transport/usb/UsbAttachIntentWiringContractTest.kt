package com.leaplink.app.transport.usb

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * O aparelho que chega no intent USB_DEVICE_ATTACHED vem com permissão USB já
 * concedida pelo sistema, válida até o cabo sair.
 *
 * Até a 0.3.1 esse objeto era registrado em log e descartado: o transporte
 * reenumerava por conta própria e pedia permissão pela API, levantando um
 * diálogo que o usuário via a cada plugada mesmo tendo marcado "sempre abrir"
 * — observado em campo em 07/10/2026. Nada quebrava visivelmente no código,
 * então nenhum teste de comportamento pegaria a volta do problema. Estes
 * contratos verificam que o fio continua ligado nas três pontas.
 */
class UsbAttachIntentWiringContractTest {

    @Test fun `the attach activity hands the device to the transport`() {
        val source = projectFile(
            "app/src/main/java/com/leaplink/app/transport/usb/UsbAttachedActivity.kt",
        ).readText()
        assertTrue(
            "UsbAttachedActivity precisa repassar o aparelho a UsbConnectionManager",
            source.contains("UsbConnectionManager.onAttachIntent("),
        )
    }

    @Test fun `MainActivity consumes the attach intent on cold start and when resumed`() {
        val source = projectFile("app/src/main/java/com/leaplink/app/MainActivity.kt").readText()
        val onCreate = source.substringAfter("override fun onCreate(").substringBefore("override fun onResume(")
        val onNewIntent = source.substringAfter("override fun onNewIntent(").substringBefore("private fun consumeUsbAttachIntent(")

        assertTrue("onCreate precisa consumir o intent de attach", onCreate.contains("consumeUsbAttachIntent(intent)"))
        assertTrue("onNewIntent precisa consumir o intent de attach", onNewIntent.contains("consumeUsbAttachIntent(intent)"))
        assertTrue(
            "consumeUsbAttachIntent precisa entregar o aparelho ao transporte",
            source.contains("UsbConnectionManager.onAttachIntent(device)"),
        )
    }

    @Test fun `the transport checks the implicit grant before raising a dialog`() {
        val source = projectFile(
            "app/src/main/java/com/leaplink/app/transport/usb/UsbConnectionManager.kt",
        ).readText()
        val consume = source.substringAfter("private fun consumeAttachIntentDevice()")
            .substringBefore("private fun startRescanTicker()")

        assertTrue("precisa consultar hasPermission do aparelho do intent", consume.contains("usbManager.hasPermission(device)"))
        assertTrue("precisa seguir para a conexão", consume.contains("requestPermissionOrConnect(device)"))
        // hasPermission vem antes de qualquer requestPermission: e o unico
        // caminho em que o dialogo e dispensado.
        val request = source.substringAfter("private fun requestPermissionOrConnect(device: UsbDevice)")
            .substringBefore("private fun onPermissionGranted(device: UsbDevice)")
        assertTrue(
            "hasPermission precisa ser consultado antes de requestPermission",
            request.indexOf("usbManager.hasPermission(device)") <
                request.indexOf("usbManager.requestPermission(device, permissionIntent)"),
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
