package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/**
 * Acha o par de interfaces de controle/dados do NCM na configuração CarPlay.
 *
 * O NCM tem duas interfaces: uma de **controle** (CDC-NCM, classe 0x02/0x0D) e
 * uma de **dados** (classe 0x0A). O detalhe que importa é o
 * **alternate setting**: a interface de dados só expõe os endpoints bulk no
 * setting [DATA_ALTERNATE_SETTING] — no setting 0 ela aparece sem endpoint
 * nenhum, de propósito, para o link ficar desligado até alguém pedir.
 *
 * Por isso a busca prefere o setting 1 e, em qualquer caso, só aceita uma
 * interface de dados que **tenha** o par bulk. Pegar o setting 0 daria uma
 * interface válida e muda.
 *
 * Esta classe só **lê descritores**; quem reivindica e seleciona é
 * [NcmUsbBridge].
 *
 * Portado do xcertplay (`transport/NcmFunctionDiscovery.kt`, GPL-3.0).
 */
object NcmFunctionDiscovery {

    const val CONTROL_CLASS = 0x02
    const val CONTROL_SUBCLASS = 0x0D
    const val DATA_CLASS = 0x0A
    const val APPLE_ETHERNET_CLASS = 0xFF
    const val APPLE_ETHERNET_SUBCLASS = 0xFD
    const val APPLE_ETHERNET_PROTOCOL = 0x01

    /** O setting que carrega os endpoints bulk. Ver o KDoc do objeto. */
    const val DATA_ALTERNATE_SETTING = 1

    data class NcmFunction(
        val control: UsbInterface,
        val data: UsbInterface,
        val statusIn: UsbEndpoint?,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
    )

    fun find(configuration: UsbConfiguration): NcmFunction? = findCdcNcm(configuration)

    private fun findCdcNcm(configuration: UsbConfiguration): NcmFunction? {
        val control = interfaces(configuration).firstOrNull {
            it.interfaceClass == CONTROL_CLASS && it.interfaceSubclass == CONTROL_SUBCLASS
        } ?: return null
        val data = interfaces(configuration)
            .filter { it.interfaceClass == DATA_CLASS && bulkEndpoints(it) != null }
            .minByOrNull { if (it.alternateSetting == DATA_ALTERNATE_SETTING) 0 else 1 }
            ?: return null
        val endpoints = bulkEndpoints(data) ?: return null
        // O endpoint de status é opcional: o link funciona sem ele.
        val statusIn = (0 until control.endpointCount)
            .map(control::getEndpoint)
            .singleOrNull {
                it.direction == UsbConstants.USB_DIR_IN &&
                    it.type == UsbConstants.USB_ENDPOINT_XFER_INT
            }
        return NcmFunction(control, data, statusIn, endpoints.first, endpoints.second)
    }

    private fun interfaces(configuration: UsbConfiguration): List<UsbInterface> =
        (0 until configuration.interfaceCount).map(configuration::getInterface)

    private fun bulkEndpoints(usbInterface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
        val input = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        val output = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        return if (input != null && output != null) input to output else null
    }
}
