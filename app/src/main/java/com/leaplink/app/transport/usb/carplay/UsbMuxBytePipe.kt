package com.leaplink.app.transport.usb.carplay

import java.io.Closeable

/**
 * O que o [UsbMuxHost] precisa do cabo: escrever bytes, ler bytes, fechar.
 *
 * Existe para **tornar o USBMUX testável**. O upstream faz o host receber a
 * classe concreta do pipe, que carrega `UsbDeviceConnection` e `UsbRequest` —
 * com isso, o handshake de versão, o descarte de quadro velho e a máquina de
 * estados TCP só podem ser exercitados com um iPhone na mão. Num projeto com a
 * cobertura do LeapLink isso não serve: são justamente as partes onde um erro
 * aparece como "o iPhone não conecta" sem dizer por quê.
 *
 * [UsbMuxPipe] é a implementação de verdade, sobre USB. Nos testes entra um
 * dublê que devolve bytes roteirizados.
 *
 * `read` devolver `null` significa **só** timeout — ver [BlockingDuplexByteStream],
 * que tem a mesma convenção e a mesma razão.
 */
interface UsbMuxBytePipe : Closeable {

    /** Escreve [data] inteiro, ou falha. */
    fun write(data: ByteArray, timeoutMillis: Int)

    /** Bytes lidos, ou `null` se o timeout passou sem nada chegar. */
    fun read(timeoutMillis: Long): ByteArray?

    override fun close()
}
