package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import com.leaplink.app.diagnostics.OalLog

/**
 * Descobre a configuração CarPlay do iPhone **pelos descritores**, não por número.
 *
 * É a correção do erro que o andaime antigo do LeapLink carregava: havia um
 * `CARPLAY_CONFIGURATION = 6` fixo em [com.leaplink.app.transport.usb.CarPlayUsbGadget].
 * O id da configuração **muda entre modelos de iPhone**, então fixá-lo faz o
 * transporte funcionar num aparelho e falhar no seguinte, com a aparência de
 * "este iPhone não suporta CarPlay".
 *
 * O que identifica a configuração certa são as **interfaces** que ela expõe:
 *
 * - o **multiplexador da Apple (USBMUX)** — classe `0xFF`, subclasse `0xFE`,
 *   protocolo `0x02`. É por ele que vão lockdown e o controle;
 * - a função **NCM/Ethernet** — é ela que sobe o link IP sobre o cabo, por onde
 *   a mídia do AirPlay trafega.
 *
 * [find] prefere a configuração que tem as três coisas (USBMUX + NCM de controle
 * + Ethernet da Apple) e aceita, como segunda opção, USBMUX + NCM. A ordem
 * importa: num iPhone que exponha mais de uma configuração com USBMUX, a que
 * não tem Ethernet não serve para vídeo.
 *
 * Portado do xcertplay (`transport/IphoneCarPlayConfiguration.kt`, GPL-3.0).
 * Ver `docs/PORTING-CARPLAY.md` seção 3.
 */
object IphoneCarPlayConfiguration {

    private const val TAG = "CarPlayUsbConfig"

    /** Multiplexador da Apple: a interface do USBMUX. */
    private const val USBMUX_CLASS = 0xFF
    private const val USBMUX_SUBCLASS = 0xFE
    private const val USBMUX_PROTOCOL = 0x02

    /** Função Ethernet proprietária da Apple que acompanha o CarPlay. */
    private const val APPLE_ETHERNET_CLASS = 0xFF
    private const val APPLE_ETHERNET_SUBCLASS = 0xFD
    private const val APPLE_ETHERNET_PROTOCOL = 0x01

    /** Interface de controle CDC-NCM (a que sobe o link IP). */
    private const val NCM_CONTROL_CLASS = 0x02
    private const val NCM_CONTROL_SUBCLASS = 0x0D

    /**
     * Endereços de endpoint preferidos do USBMUX.
     *
     * São só preferência: se o descritor trouxer outros, [usbMuxEndpoints] usa o
     * par bulk único que existir. Fixar o endereço aqui seria repetir, num nível
     * abaixo, o mesmo erro do número de configuração fixo.
     */
    private const val PREFERRED_USBMUX_OUT = 0x04
    private const val PREFERRED_USBMUX_IN = 0x85

    /**
     * A configuração CarPlay do [device], ou `null` se nenhuma serve.
     *
     * Registra sempre o que achou e o que havia: no carro, essa linha é a
     * diferença entre "o iPhone não reenumerou" e "reenumerou e não tem a
     * interface que precisamos" — dois defeitos com conserto diferente.
     *
     * [log] falso serve a quem consulta em laço (a espera da reenumeração):
     * uma linha a cada 100 ms encheria o registro que sobe na telemetria.
     */
    /**
     * Só o modo CarPlay traz a Apple Ethernet; o iOS 17+ oferece USBMUX e NCM sem ela
     * (DiPlay 817ff3fa, #634: iOS 26 nessa configuração faz iAP2 e nunca abre o AirPlay).
     */
    fun isCarPlayMode(configuration: UsbConfiguration): Boolean =
        usbMuxInterface(configuration) != null && hasCdcNcm(configuration) && hasAppleEthernet(configuration)

    fun find(device: UsbDevice, log: Boolean = true): UsbConfiguration? {
        val configurations = (0 until device.configurationCount).map(device::getConfiguration)
        val chosen = configurations.firstOrNull {
            usbMuxInterface(it) != null && hasCdcNcm(it) && hasAppleEthernet(it)
        } ?: configurations.firstOrNull {
            usbMuxInterface(it) != null && hasCdcNcm(it)
        }
        if (log) {
            OalLog.i(
                TAG,
                "carplay config chosen=${chosen?.id} " +
                    "available=${configurations.map { it.id }} detail=${chosen?.let(::describe)}",
            )
        }
        return chosen
    }

    /**
     * Resumo de uma linha das interfaces da configuração, para o log.
     *
     * Formato `id/alt:classe.subclasse.protocolo xN` por interface — compacto o
     * bastante para caber numa linha de logcat do carro e completo o bastante
     * para dizer, de longe, por que a configuração foi ou não escolhida.
     */
    fun describe(configuration: UsbConfiguration): String =
        (0 until configuration.interfaceCount).joinToString(",") { index ->
            val usbInterface = configuration.getInterface(index)
            "${usbInterface.id}/${usbInterface.alternateSetting}" +
                ":${usbInterface.interfaceClass.toString(16)}" +
                ".${usbInterface.interfaceSubclass.toString(16)}" +
                ".${usbInterface.interfaceProtocol.toString(16)}" +
                "x${usbInterface.endpointCount}"
        }

    /** A interface do multiplexador nesta configuração, ou `null`. */
    fun usbMuxInterface(configuration: UsbConfiguration): UsbInterface? =
        (0 until configuration.interfaceCount).map(configuration::getInterface).firstOrNull {
            it.interfaceClass == USBMUX_CLASS &&
                it.interfaceSubclass == USBMUX_SUBCLASS &&
                it.interfaceProtocol == USBMUX_PROTOCOL
        }

    /**
     * O par bulk (saída, entrada) do multiplexador, ou `null` se faltar um lado.
     *
     * Tenta o endereço preferido e, se não houver, aceita o **único** bulk de
     * cada direção. `singleOrNull` e não `firstOrNull` de propósito: com mais de
     * um bulk por direção e nenhum no endereço esperado, escolher às cegas
     * abriria o pipe errado e o sintoma apareceria muito depois, como silêncio
     * no USBMUX.
     */
    fun usbMuxEndpoints(usbInterface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
        val out = endpoints.firstOrNull {
            it.address == PREFERRED_USBMUX_OUT &&
                it.direction == UsbConstants.USB_DIR_OUT &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        val input = endpoints.firstOrNull {
            it.address == PREFERRED_USBMUX_IN &&
                it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        return if (out != null && input != null) out to input else null
    }

    private fun hasCdcNcm(configuration: UsbConfiguration): Boolean =
        (0 until configuration.interfaceCount).map(configuration::getInterface).any {
            it.interfaceClass == NCM_CONTROL_CLASS && it.interfaceSubclass == NCM_CONTROL_SUBCLASS
        }

    private fun hasAppleEthernet(configuration: UsbConfiguration): Boolean =
        (0 until configuration.interfaceCount).map(configuration::getInterface).any {
            it.interfaceClass == APPLE_ETHERNET_CLASS &&
                it.interfaceSubclass == APPLE_ETHERNET_SUBCLASS &&
                it.interfaceProtocol == APPLE_ETHERNET_PROTOCOL
        }
}
