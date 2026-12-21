package com.leaplink.app.transport.usb.carplay

import java.io.Closeable

/**
 * Fluxo de bytes bloqueante, ordenado e full-duplex.
 *
 * O contrato dos dois retornos de [recv] é o que importa, e é fácil de errar:
 *
 * - `null` significa **só** que o timeout expirou. A conexão segue viva.
 * - array **vazio** significa que o outro lado encerrou a saída (FIN), ou que
 *   fechamos localmente. Aí não vem mais nada.
 *
 * Confundir os dois é o que transforma um silêncio normal em sessão derrubada —
 * exatamente o defeito que o Android Auto do LeapLink teve com o watchdog de
 * vídeo contando durante a pausa.
 *
 * Implementações podem partir ou juntar escritas à vontade. Chamadas pertencem a
 * uma thread de trabalho, nunca à principal.
 *
 * Portado do xcertplay (`transport/BlockingDuplexByteStream.kt`, GPL-3.0).
 */
interface BlockingDuplexByteStream : Closeable {

    fun send(data: ByteArray)

    fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray?

    override fun close()
}
