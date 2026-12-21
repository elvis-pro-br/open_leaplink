package com.leaplink.app.transport.usb.carplay

/**
 * "Modo de compatibilidade do AirPlay com fio" (29/10/2026). Padrão desligado.
 *
 * Ligado, o CarPlay por cabo volta ao I/O USB da 0.4.1g: o USBMUX lê com um `UsbRequest`
 * novo por leitura (cancelado e drenado no timeout, [LegacyUsbMuxPipe] + [UsbRequestQueue])
 * e escreve com `bulkTransfer`; o NCM escreve e lê o status com `bulkTransfer` e colhe a
 * leitura pela própria [UsbRequestQueue], sem [UsbCompletionHub].
 *
 * Por quê: na 0.4.1h (carro do dono, 29/10) o cabo falhou 3 de 3 logo depois do SYN-ACK do
 * lockdown — o iPhone nunca respondeu ao primeiro dado — e na 0.4.1g, com o mesmo iPhone,
 * respondia em 3 ms. O que mudou nesse caminho foi o coletor único com requests
 * persistentes. O modo isola a regressão sem nova build; o custo é voltar às travadas de
 * coleta de lixo do `bulkTransfer` (ver [UsbCompletionHub]).
 *
 * Lido uma vez por montagem do cabo ([CarPlayController]); vale para a próxima conexão.
 */
object CarPlayUsbCompat {
    @Volatile
    var legacyUsbIo: Boolean = false

    fun label(): String = if (legacyUsbIo) "compat-0.4.1g" else "padrão"
}
