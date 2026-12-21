package com.leaplink.app.carlinkit.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.leaplink.app.transport.usb.CarlinkitUsbGadget

/**
 * O cano real: a interface de fornecedor do dongle, com o par bulk aberto.
 *
 * Portado de `UsbDeviceWrapper.open` e `claimBulkInterface` do carlink_native,
 * com uma diferença: entre as interfaces com par bulk, prefere a de classe de
 * fornecedor com os endpoints da ficha ([CarlinkitUsbGadget.BULK_ENDPOINT_OUT]/
 * [CarlinkitUsbGadget.BULK_ENDPOINT_IN]), e só então aceita a primeira que tiver
 * o par — o mesmo dongle tem um perfil de rede que não é o caminho.
 *
 * A permissão USB é de quem chama: [open] só abre se ela já existe.
 */
class CarlinkitUsbPipe private constructor(
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
) : CarlinkitBytePipe {

    /** Endereços abertos, para o registro: "in=0x81 out=0x01". */
    val description: String
        get() = "if=${iface.id} in=0x%02X out=0x%02X".format(inEndpoint.address, outEndpoint.address)

    @Volatile private var closed = false

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (closed) return -1
        return connection.bulkTransfer(inEndpoint, buffer, offset, length, timeoutMs)
    }

    override fun write(data: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        return connection.bulkTransfer(outEndpoint, data, data.size, timeoutMs)
    }

    /** Solta a interface e fecha a conexão; uma leitura pendente volta com -1. */
    override fun close() {
        if (closed) return
        closed = true
        runCatching { connection.releaseInterface(iface) }
        runCatching { connection.close() }
    }

    class OpenException(message: String) : Exception(message)

    companion object {
        @Throws(OpenException::class)
        fun open(usbManager: UsbManager, device: UsbDevice): CarlinkitUsbPipe {
            if (!usbManager.hasPermission(device)) throw OpenException("sem permissão USB")
            val connection = usbManager.openDevice(device) ?: throw OpenException("openDevice devolveu null")
            val candidates = (0 until device.interfaceCount).mapNotNull { index ->
                val iface = device.getInterface(index)
                val endpoints = (0 until iface.endpointCount).map(iface::getEndpoint)
                    .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                val inEp = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
                val outEp = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                if (inEp != null && outEp != null) Triple(iface, inEp, outEp) else null
            }
            val chosen = candidates.firstOrNull { (iface, inEp, outEp) ->
                iface.interfaceClass == CarlinkitUsbGadget.INTERFACE_CLASS &&
                    inEp.address == CarlinkitUsbGadget.BULK_ENDPOINT_IN &&
                    outEp.address == CarlinkitUsbGadget.BULK_ENDPOINT_OUT
            } ?: candidates.firstOrNull()
            if (chosen == null) {
                connection.close()
                throw OpenException("nenhuma interface com par bulk (${device.interfaceCount} interfaces)")
            }
            val (iface, inEp, outEp) = chosen
            if (!connection.claimInterface(iface, true)) {
                connection.close()
                throw OpenException("claimInterface recusou a interface ${iface.id}")
            }
            return CarlinkitUsbPipe(connection, iface, inEp, outEp)
        }
    }
}
