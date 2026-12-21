package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage

/**
 * O degrau mais ingrato do CarPlay com fio: tirar o iPhone do modo comum e trazê-lo
 * de volta ao barramento já na configuração CarPlay, com permissão USB na mão.
 *
 * Mora numa classe própria porque **dois** caminhos precisam dele — a sondagem de
 * diagnóstico ([CarPlayHandshakeProbe]) e a sessão de verdade
 * ([CarPlaySessionCoordinator], via `CarPlayUsbWiredStack`) — e porque duas cópias
 * dele divergiriam exatamente nos dois detalhes que custaram caro em campo:
 *
 * 1. **A carência de permissão implícita.** Quando a central concede a permissão
 *    sozinha (o filtro de dispositivo do manifesto), o broadcast chega **depois** da
 *    primeira consulta. Pedir o diálogo antes de esperar essa carência é o defeito
 *    que o teste de 07/10 pegou no Android Auto: o usuário vê um pedido de permissão
 *    a cada plugada. Aqui a espera vem primeiro, e o diálogo só se ela não vier.
 * 2. **A configuração CarPlay não tem número fixo.** O id muda por modelo de iPhone,
 *    então quem decide é o descritor ([IphoneCarPlayConfiguration.find]), e o pedido
 *    `0x52` pode precisar de mais de uma tentativa.
 *
 * Esta classe não abre USBMUX, não fala lockdown e não registra telemetria por conta:
 * ela avisa por [onStage]/[onFail] e devolve o aparelho pronto.
 */
internal class IphoneCarPlayBringUp(
    private val usbManager: UsbManager,
    private val host: IphoneUsbHost,
    private val implicitPermissionGraceMs: Long,
    private val isCancelled: () -> Boolean,
    private val onStatus: (String) -> Unit,
) {
    /** O que o próximo degrau precisa: o aparelho atual e a configuração encontrada. */
    data class Ready(val device: UsbDevice, val configuration: UsbConfiguration)

    /**
     * Devolve o iPhone já na configuração CarPlay, ou `null` — e nesse caso [onFail]
     * já disse em que degrau parou. Reenumera até [MAX_REENUMERATIONS] vezes.
     */
    fun awaitCarPlayConfiguration(
        initial: UsbDevice,
        onStage: (Stage, String?) -> Unit,
        onFail: (Stage, String) -> Unit,
    ): Ready? {
        var device = initial
        var attempts = 0
        while (true) {
            val found = IphoneCarPlayConfiguration.find(device)
            // Com Apple Ethernet é o modo CarPlay: usa. Sem ela (iOS 17+ fora do modo
            // CarPlay), só depois de pedir o modo uma vez (DiPlay 817ff3fa, #634).
            if (found != null && (IphoneCarPlayConfiguration.isCarPlayMode(found) || attempts > 0)) {
                if (!IphoneCarPlayConfiguration.isCarPlayMode(found)) {
                    OalLog.i(TAG, "usando a configuração ${found.id} sem Apple Ethernet após $attempts pedido(s)")
                }
                return Ready(device, found)
            }
            if (found != null) OalLog.i(TAG, "configuração ${found.id} sem Apple Ethernet; pedindo o modo CarPlay")
            if (attempts >= MAX_REENUMERATIONS) {
                onFail(Stage.REENUMERATED, "o iPhone não expôs a configuração CarPlay")
                return null
            }
            // Cancelada antes do 0x52, a montagem não reenumera: o pedido é o único degrau
            // que o usuário vê (o telefone some e volta), e não pode sair de uma sessão
            // que já não é de ninguém.
            if (isCancelled()) {
                onFail(Stage.VENDOR_REQUEST_SENT, CANCELLED)
                return null
            }
            attempts++
            var transition: IphoneUsbHost.TransitionResult? = null
            host.requestCarPlayReenumerationAsync(device, INLINE) { transition = it }
            when (val result = transition) {
                is IphoneUsbHost.TransitionResult.Failed -> {
                    // iPhone que recusa o pedido (iOS antigo, bloqueado) ainda tenta na
                    // configuração que já oferecia, como antes.
                    if (found != null) {
                        OalLog.i(TAG, "pedido do modo CarPlay recusado; usando a configuração ${found.id} " +
                            "sem Apple Ethernet: ${result.error.message}")
                        return Ready(device, found)
                    }
                    onFail(Stage.VENDOR_REQUEST_SENT, result.error.message ?: "pedido 0x52 falhou")
                    return null
                }
                else -> onStage(Stage.VENDOR_REQUEST_SENT, "tentativa=$attempts")
            }
            device = awaitCarPlayDevice(device) ?: run {
                onFail(Stage.REENUMERATED, "o iPhone não voltou ao barramento")
                return null
            }
            onStage(Stage.REENUMERATED, "pid=%04X".format(device.productId))
            if (!ensurePermission(device)) {
                onFail(Stage.REENUMERATED, "sem permissão USB depois da reenumeração")
                return null
            }
        }
    }

    /** Concessão implícita primeiro; diálogo só se ela não vier. */
    fun ensurePermission(device: UsbDevice): Boolean {
        // Conferido antes até da permissão já concedida: sem isto, uma montagem
        // cancelada antes de começar seguia direto para o 0x52.
        if (isCancelled()) return false
        if (usbManager.hasPermission(device)) return true
        // A carência conta do attach: plugado há mais tempo, o filtro já teve a vez dele
        // e o diálogo sai na hora, como no DiPlay (C10, 14/10: 5 s parados à toa).
        val grace = com.leaplink.app.transport.usb.UsbAttachClock.remainingGraceMs(device, implicitPermissionGraceMs)
        var waited = 0L
        while (waited < grace && !isCancelled()) {
            Thread.sleep(POLL_MS)
            waited += POLL_MS
            if (usbManager.hasPermission(device)) {
                OalLog.i(TAG, "permissão implícita do iPhone chegou em ${waited}ms")
                return true
            }
        }
        // O laço acima sai por dois motivos: a carência acabou, ou a montagem foi
        // cancelada. Só o primeiro pede o diálogo — o segundo mostraria ao usuário um
        // pedido de uma tentativa que já desistiu (R2-08). Conferido aqui, colado ao
        // efeito externo.
        if (isCancelled()) return false
        OalLog.i(TAG, "sem permissão implícita em ${grace}ms " +
            "(attach há ${com.leaplink.app.transport.usb.UsbAttachClock.sinceAttachMs(device) ?: "?"}ms); pedindo")
        onStatus("CarPlay: autorize o acesso ao iPhone na tela da central")
        host.requestPermission(device)
        // Algumas centrais concedem sem entregar o broadcast; a consulta direta
        // cobre esse caso e o normal.
        waited = 0L
        while (waited < PERMISSION_DIALOG_MS && !isCancelled()) {
            Thread.sleep(POLL_MS)
            waited += POLL_MS
            if (usbManager.hasPermission(device)) return true
        }
        return false
    }

    /**
     * Espera o iPhone voltar ao barramento já com a configuração CarPlay.
     *
     * Registra quando o aparelho some e quando volta (com outro nome de dispositivo),
     * para o log separar "não reenumerou" de "reenumerou sem a configuração CarPlay".
     */
    private fun awaitCarPlayDevice(previous: UsbDevice): UsbDevice? {
        var waited = 0L
        var gone = false
        while (waited < REENUMERATION_WAIT_MS && !isCancelled()) {
            Thread.sleep(POLL_MS)
            waited += POLL_MS
            val apple = host.discover()
            if (!gone && apple.none { it.deviceName == previous.deviceName }) {
                gone = true
                OalLog.i(TAG, "iPhone saiu do barramento em ${waited}ms")
            }
            apple.firstOrNull { IphoneCarPlayConfiguration.find(it, log = false) != null }?.let {
                OalLog.i(TAG, "iPhone voltou como ${it.deviceName} em ${waited}ms")
                IphoneCarPlayConfiguration.find(it)
                return it
            }
        }
        val now = host.discover()
        OalLog.i(TAG, "sem configuração CarPlay em ${REENUMERATION_WAIT_MS}ms; saiu=$gone " +
            "agora=${now.map { it.deviceName }}")
        now.firstOrNull()?.let { IphoneCarPlayConfiguration.find(it) }
        return null
    }

    private companion object {
        const val TAG = "CarPlayBringUp"
        const val MAX_REENUMERATIONS = 2
        const val POLL_MS = 100L
        const val REENUMERATION_WAIT_MS = 10_000L
        const val PERMISSION_DIALOG_MS = 60_000L
        const val CANCELLED = "cancelado"

        /** Executor que roda na hora: quem chama já está na thread de trabalho. */
        val INLINE = java.util.concurrent.Executor { it.run() }
    }
}
