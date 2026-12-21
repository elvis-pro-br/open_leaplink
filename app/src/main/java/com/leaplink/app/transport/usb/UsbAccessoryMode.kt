package com.leaplink.app.transport.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.leaplink.app.diagnostics.OalLog

/**
 * Performs the AOA v2 handshake to switch a USB device into Android Accessory mode.
 *
 * Sequence:
 *   1. GET_PROTOCOL (51) — verify device supports AOA v1+
 *   2. SEND_STRING (52) × 6 — send accessory identity strings
 *   3. START (53) — device re-enumerates as Google Accessory (18D1:2D00/2D01)
 */
object UsbAccessoryMode {

    private const val TAG = "UsbAccessoryMode"

    /** Resultado da troca, separando "não fala AOA" de falha transitória. */
    enum class SwitchResult {
        /** START aceito; o aparelho vai reenumerar como acessório. */
        STARTED,
        /** GET_PROTOCOL respondeu < 1: não é um celular Android. */
        NOT_AOA,
        /** Respondeu AOA mas a troca falhou depois — vale tentar de novo. */
        FAILED,
        /** Nem abriu o dispositivo; nada se sabe sobre ele. */
        OPEN_FAILED,
    }

    /**
     * Só pergunta GET_PROTOCOL, sem trocar o aparelho de modo.
     *
     * @return true se fala AOA, false se respondeu < 1, null se nem abriu.
     */
    fun probe(usbManager: UsbManager, device: UsbDevice): Boolean? {
        val connection = usbManager.openDevice(device) ?: return null
        return try {
            val version = getProtocol(connection)
            OalLog.i(TAG, "AOA probe ${device.deviceName}: protocol $version")
            version >= 1
        } finally {
            connection.close()
        }
    }

    /**
     * Initiate AOA switch on the given device. After success, the device will
     * disconnect and re-enumerate with Google Accessory VID/PID.
     */
    fun switchToAccessory(usbManager: UsbManager, device: UsbDevice): SwitchResult {
        val connection = usbManager.openDevice(device)
        if (connection == null) {
            OalLog.e(TAG, "Failed to open USB device: ${device.deviceName}")
            return SwitchResult.OPEN_FAILED
        }

        try {
            // Step 1: GET_PROTOCOL — check AOA version support
            val version = getProtocol(connection)
            if (version < 1) {
                OalLog.e(TAG, "Device does not support AOA (protocol version: $version)")
                return SwitchResult.NOT_AOA
            }
            OalLog.i(TAG, "Device supports AOA v$version")

            // Step 2: SEND_STRING — send accessory identity
            if (!sendString(connection, UsbConstants.ACC_IDX_MANUFACTURER, UsbConstants.MANUFACTURER)) return SwitchResult.FAILED
            if (!sendString(connection, UsbConstants.ACC_IDX_MODEL, UsbConstants.MODEL)) return SwitchResult.FAILED
            if (!sendString(connection, UsbConstants.ACC_IDX_DESCRIPTION, UsbConstants.DESCRIPTION)) return SwitchResult.FAILED
            if (!sendString(connection, UsbConstants.ACC_IDX_VERSION, UsbConstants.VERSION)) return SwitchResult.FAILED
            if (!sendString(connection, UsbConstants.ACC_IDX_URI, UsbConstants.URI)) return SwitchResult.FAILED
            if (!sendString(connection, UsbConstants.ACC_IDX_SERIAL, UsbConstants.SERIAL)) return SwitchResult.FAILED

            // Step 3: START — device will re-enumerate
            val startResult = connection.controlTransfer(
                UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT,
                UsbConstants.ACC_REQ_START,
                0, 0,
                null, 0,
                UsbConstants.USB_TIMEOUT_MS
            )
            if (startResult < 0) {
                OalLog.e(TAG, "ACC_REQ_START failed: $startResult")
                return SwitchResult.FAILED
            }

            OalLog.i(TAG, "AOA switch initiated — device will re-enumerate as accessory")
            return SwitchResult.STARTED
        } finally {
            connection.close()
        }
    }

    /**
     * Pede ao aparelho **ja em modo acessorio** que reinicie o acessorio.
     *
     * Para o celular, sair e voltar do modo acessorio equivale a desplugar e
     * replugar o cabo — que e exatamente o gesto que o testador precisava fazer
     * a mao para voltar a projetar (campo, 07/10/2026). O caminho normal nao
     * serve aqui: `switchToAccessory` comeca por GET_PROTOCOL, e um aparelho
     * que ja esta em modo acessorio responde -1, que lemos como "nao suporta
     * AOA".
     *
     * Nem todo telefone honra um START repetido; os que ignoram simplesmente
     * nao reenumeram, e o chamador segue com o aparelho do jeito que estava.
     * Por isso isto e um ultimo recurso, atras de um toque do usuario, nunca
     * automatico: disparar sozinho a cada abertura derrubaria sessao saudavel.
     *
     * @return true se o pedido foi aceito pelo aparelho
     */
    /**
     * Reset de porta (USBDEVFS_RESET): o equivalente a tirar e pôr o cabo.
     * O celular sai do modo acessório e volta com a identidade normal; o
     * Android Auto abandona a sessão anterior. Degrau seguinte a
     * [restartAccessory] quando o aparelho ignora o START.
     */
    fun resetPort(usbManager: UsbManager, device: UsbDevice): Boolean {
        val connection = usbManager.openDevice(device) ?: run {
            OalLog.w(TAG, "Could not open ${device.deviceName} for a port reset")
            return false
        }
        return try {
            val rc = com.leaplink.app.transport.aasdk.AasdkNative
                .nativeUsbResetDevice(connection.fileDescriptor)
            if (rc == 0) OalLog.i(TAG, "USB port reset sent to ${device.deviceName}")
            else OalLog.w(TAG, "USB port reset failed on ${device.deviceName}: $rc")
            rc == 0
        } catch (e: Throwable) {
            OalLog.w(TAG, "USB port reset unavailable: ${e.message}")
            false
        } finally {
            connection.close()
        }
    }

    fun restartAccessory(usbManager: UsbManager, device: UsbDevice): Boolean {
        val connection = usbManager.openDevice(device)
        if (connection == null) {
            OalLog.w(TAG, "Could not open ${device.deviceName} to restart accessory mode")
            return false
        }
        return try {
            val result = connection.controlTransfer(
                UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT,
                UsbConstants.ACC_REQ_START,
                0, 0,
                null, 0,
                UsbConstants.USB_TIMEOUT_MS
            )
            if (result < 0) {
                OalLog.w(TAG, "Accessory restart refused by device ($result) — leaving it as it was")
                false
            } else {
                OalLog.i(TAG, "Accessory restart requested — expecting re-enumeration")
                true
            }
        } finally {
            connection.close()
        }
    }

    private fun getProtocol(connection: UsbDeviceConnection): Int {
        val buffer = ByteArray(2)
        val result = connection.controlTransfer(
            UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_IN,
            UsbConstants.ACC_REQ_GET_PROTOCOL,
            0, 0,
            buffer, 2,
            UsbConstants.USB_TIMEOUT_MS
        )
        if (result < 0) {
            OalLog.e(TAG, "GET_PROTOCOL failed: $result")
            return -1
        }
        return (buffer[1].toInt() and 0xFF shl 8) or (buffer[0].toInt() and 0xFF)
    }

    private fun sendString(connection: UsbDeviceConnection, index: Int, value: String): Boolean {
        val data = value.toByteArray(Charsets.UTF_8)
        val result = connection.controlTransfer(
            UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT,
            UsbConstants.ACC_REQ_SEND_STRING,
            0, index,
            data, data.size,
            UsbConstants.USB_TIMEOUT_MS
        )
        if (result < 0) {
            OalLog.e(TAG, "SEND_STRING index=$index failed: $result")
            return false
        }
        return true
    }
}
