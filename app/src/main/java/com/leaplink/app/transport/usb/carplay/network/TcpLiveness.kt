// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: network/TcpLiveness.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.network

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.net.Socket

/**
 * Detecta o telefone que sumiu **sem** tratar como falha uma tela de CarPlay
 * legitimamente parada.
 *
 * Sem isto, um TCP cujo par desapareceu (cabo puxado no meio de uma escrita, iPhone
 * suspenso com o túnel de pé) só morre quando o kernel desiste — minutos. Silêncio
 * de protocolo não é o critério (tela parada é legítima); saúde do TCP é: o kernel
 * sonda depois de 10 s ociosos, a cada 3 s, desiste após 3 sondas, e uma escrita sem
 * ACK por 20 s derruba a conexão.
 *
 * O minSdk do LeapLink é 30, então o ramo pré-29 do upstream (em que `fromSocket`
 * tomava posse do descritor original) não existe aqui. Fora do Android (testes de
 * JVM), as chamadas de `android.*` lançam e o ajuste é só registrado como ausente.
 */
internal object TcpLiveness {
    // Linux UAPI <linux/tcp.h>; o SDK não expõe estes três em OsConstants.
    private const val TCP_KEEPIDLE = 4
    private const val TCP_KEEPINTVL = 5
    private const val TCP_KEEPCNT = 6

    const val KEEP_IDLE_SECONDS = 10
    const val KEEP_INTERVAL_SECONDS = 3
    const val KEEP_COUNT = 3
    const val USER_TIMEOUT_MILLIS = 20_000

    fun configure(socket: Socket, label: String, diagnostic: (String) -> Unit) {
        runCatching { socket.keepAlive = true }
        try {
            ParcelFileDescriptor.fromSocket(socket).use { duplicate ->
                val fd = duplicate.fileDescriptor
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, KEEP_IDLE_SECONDS)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, KEEP_INTERVAL_SECONDS)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, KEEP_COUNT)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_USER_TIMEOUT, USER_TIMEOUT_MILLIS)
            }
            diagnostic(
                "tcp liveness $label idle=${KEEP_IDLE_SECONDS}s interval=${KEEP_INTERVAL_SECONDS}s " +
                    "count=$KEEP_COUNT deadline=${USER_TIMEOUT_MILLIS}ms",
            )
        } catch (failure: Throwable) {
            // Melhor esforço: sem o ajuste, vale o keepalive padrão do kernel.
            diagnostic("tcp liveness $label indisponível failureClass=${failure.javaClass.simpleName}")
        }
    }
}
