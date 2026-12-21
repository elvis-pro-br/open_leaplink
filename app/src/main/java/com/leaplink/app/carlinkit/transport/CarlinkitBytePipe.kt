package com.leaplink.app.carlinkit.transport

import java.io.Closeable

/**
 * O par bulk do dongle visto como dois fluxos de bytes.
 *
 * Existe para o leitor de quadros e o enlace ([CarlinkitFrameReader],
 * [CarlinkitLink]) serem testados em JVM com um cano dublê, sem dongle — o
 * mesmo papel do `UsbMuxBytePipe` no CarPlay. A implementação real é
 * [CarlinkitUsbPipe].
 */
interface CarlinkitBytePipe : Closeable {

    /**
     * Lê até [length] bytes em [buffer] a partir de [offset].
     *
     * @return quantos bytes chegaram; `-1` quando nada chegou em [timeoutMs]
     *         (no USB, o mesmo código cobre tempo esgotado e erro).
     */
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    /** Escreve [data] inteiro. @return bytes escritos, ou negativo na falha. */
    fun write(data: ByteArray, timeoutMs: Int): Int
}
