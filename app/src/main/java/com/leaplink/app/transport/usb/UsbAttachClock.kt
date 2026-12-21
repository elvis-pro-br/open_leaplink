package com.leaplink.app.transport.usb

import android.hardware.usb.UsbDevice
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Quando cada aparelho USB chegou ao barramento, pelo nome do nó (`/dev/bus/usb/...`).
 *
 * A permissão implícita (filtro do manifesto) chega logo depois do attach, ou não
 * chega. Quem espera por ela conta a carência a partir daqui, não de quando começou a
 * montar: um iPhone plugado há 6 s, à espera do usuário, não ganha mais 5 s de espera
 * antes do pedido de permissão (C10, 14/10).
 */
object UsbAttachClock {
    private val attachedAt = ConcurrentHashMap<String, Long>()

    fun onAttached(device: UsbDevice) {
        attachedAt[device.deviceName] = SystemClock.elapsedRealtime()
    }

    fun onDetached(device: UsbDevice) {
        attachedAt.remove(device.deviceName)
    }

    /** Milissegundos desde o attach de [device], ou `null` se o app não viu o attach. */
    fun sinceAttachMs(device: UsbDevice): Long? =
        attachedAt[device.deviceName]?.let { SystemClock.elapsedRealtime() - it }

    /** O que resta de [graceMs] contado do attach; a carência inteira se o attach não foi visto. */
    fun remainingGraceMs(device: UsbDevice, graceMs: Long): Long {
        val since = sinceAttachMs(device) ?: return graceMs
        return (graceMs - since).coerceAtLeast(0)
    }
}
