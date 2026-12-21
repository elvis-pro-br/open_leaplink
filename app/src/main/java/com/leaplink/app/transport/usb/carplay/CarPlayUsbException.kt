package com.leaplink.app.transport.usb.carplay

import java.io.IOException

/**
 * Falhas do transporte USB do CarPlay, separadas por **quem tem de agir**.
 *
 * O LeapLink já aprendeu, no Android Auto, que colapsar motivos diferentes numa
 * mensagem só custa caro em campo: no teste de 07/10/2026 o testador viu a mesma
 * frase para causas que pedem ações opostas (ver `SettingsViewModel.telemetryFailureText`).
 * Aqui a distinção nasce no tipo, não no texto:
 *
 * - [PermissionDenied] — o usuário recusou, ou a permissão USB sumiu. Ação é dele.
 * - [DeviceUnavailable] — o aparelho saiu do barramento ou não abre. Ação é
 *   replugar; para nós, reenumerar e tentar de novo.
 * - [TimedOut] — o iPhone não respondeu no prazo. Vale repetir.
 * - [Protocol] — veio byte que não bate com o protocolo. **Não** vale repetir:
 *   repetir dá o mesmo resultado, e o que importa é o registro para diagnóstico.
 *
 * É [IOException] de propósito: o chamador que só quer saber "falhou o I/O"
 * continua pegando um tipo só.
 *
 * Portado do xcertplay (`transport/IphoneUsbHost.kt`, GPL-3.0), com os nomes
 * reenquadrados no padrão do LeapLink. Ver `docs/PORTING-CARPLAY.md`.
 */
sealed class CarPlayUsbException(message: String, cause: Throwable? = null) :
    IOException(message, cause) {

    /** O usuário recusou a permissão USB, ou ela foi revogada. */
    class PermissionDenied(message: String, cause: Throwable? = null) :
        CarPlayUsbException(message, cause)

    /** O aparelho não está mais no barramento, ou não foi possível abri-lo. */
    class DeviceUnavailable(message: String, cause: Throwable? = null) :
        CarPlayUsbException(message, cause)

    /** O iPhone não respondeu dentro do prazo. Repetir é legítimo. */
    class TimedOut(message: String, cause: Throwable? = null) :
        CarPlayUsbException(message, cause)

    /** Byte fora do protocolo. Repetir não ajuda; o valor está no registro. */
    class Protocol(message: String) : CarPlayUsbException(message)
}

/** Identidade USB (fabricante, produto) — par cru de descritor. */
data class CarPlayUsbDeviceId(val vendorId: Int, val productId: Int)
