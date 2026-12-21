package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * O que passa pelo link de rede do cabo (NCM), para o log de campo.
 *
 * Pergunta que motivou (C10, 10/10/2026, tarde): depois do `0x4301` o iPhone
 * nunca abre o AirPlay. O log não mostrava o que ele tentou pela rede — se
 * mandou NS/RS procurando a central, se chegou SYN para a porta do AirPlay e a
 * resposta se perdeu — nem quais quadros nossos sumiram enquanto o bulk OUT
 * estava em NAK. Aqui fica isso: os primeiros [DETAIL_LIMIT] quadros de cada
 * sentido descritos um a um, e um resumo com contadores no fechamento.
 *
 * Nada de conteúdo: só tipo (ICMPv6/TCP/UDP), portas, flags TCP e tamanho.
 */
internal class NcmFrameTrace(private val tag: String) {
    private val openedAt = System.nanoTime()
    private val rxCount = AtomicInteger()
    private val txCount = AtomicInteger()
    private val txDropped = AtomicInteger()
    private val txDroppedNoPeer = AtomicInteger()
    private val rxBytes = AtomicLong()
    private val txBytes = AtomicLong()
    private val firstRxMs = AtomicLong(-1)
    private val firstTxOkMs = AtomicLong(-1)
    private val rxKinds = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val txKinds = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    fun onRx(frame: ByteArray) = onRx(frame, 0, frame.size)

    /**
     * Um quadro recebido em [frame] a partir de [offset]. Por pacote só contadores e uma
     * categoria constante; o texto completo só nos primeiros [DETAIL_LIMIT] (até 28/10/2026 eram
     * vários `String` por pacote, ~1.500 pacotes/s no vídeo por cabo).
     */
    fun onRx(frame: ByteArray, offset: Int, length: Int) {
        val n = rxCount.incrementAndGet()
        rxBytes.addAndGet(length.toLong())
        firstRxMs.compareAndSet(-1, elapsedMs())
        rxKinds.getOrPut(category(frame, offset, length)) { AtomicInteger() }.incrementAndGet()
        if (n <= DETAIL_LIMIT) {
            OalLog.i(tag, "ncm rx #$n +${elapsedMs()}ms ${describe(frame.copyOfRange(offset, offset + length))}")
        }
    }

    /** [delivered] = o bulk OUT aceitou; senão o quadro se perdeu no NAK. */
    fun onTx(frame: ByteArray, delivered: Boolean) = onTx(frame, 0, frame.size, delivered)

    fun onTx(frame: ByteArray, offset: Int, length: Int, delivered: Boolean) {
        val n = txCount.incrementAndGet()
        if (delivered) {
            txBytes.addAndGet(length.toLong())
            firstTxOkMs.compareAndSet(-1, elapsedMs())
        } else {
            txDropped.incrementAndGet()
        }
        txKinds.getOrPut(category(frame, offset, length)) { AtomicInteger() }.incrementAndGet()
        if (n <= DETAIL_LIMIT) {
            OalLog.i(tag, "ncm tx #$n +${elapsedMs()}ms ${if (delivered) "ok" else "DROPPED(nak)"} " +
                describe(frame.copyOfRange(offset, offset + length)))
        }
    }

    /** Pacote do túnel descartado antes de virar quadro: ainda sem MAC do iPhone para unicast. */
    fun onTxNoPeer(ipv6: ByteArray) {
        val n = txDroppedNoPeer.incrementAndGet()
        if (n <= DETAIL_LIMIT) OalLog.i(tag, "ncm tx DROPPED(no_peer_mac) +${elapsedMs()}ms ${describeIpv6(ipv6, 0)}")
    }

    fun summary(reason: String) {
        OalLog.i(tag, "ncm trace summary reason=$reason aliveMs=${elapsedMs()} " +
            "rx=${rxCount.get()}/${rxBytes.get()}B firstRxMs=${firstRxMs.get()} rxKinds=${counts(rxKinds)} " +
            "tx=${txCount.get()} txOk=${txCount.get() - txDropped.get()}/${txBytes.get()}B " +
            "txDroppedNak=${txDropped.get()} txDroppedNoPeer=${txDroppedNoPeer.get()} " +
            "firstTxOkMs=${firstTxOkMs.get()} txKinds=${counts(txKinds)}")
    }

    private fun elapsedMs() = (System.nanoTime() - openedAt) / 1_000_000L

    private fun counts(map: Map<String, AtomicInteger>) =
        map.entries.sortedBy { it.key }.joinToString(",", "[", "]") { "${it.key}=${it.value.get()}" }

    companion object {
        const val DETAIL_LIMIT = 80

        /**
         * A categoria dos contadores (a primeira palavra de [describe]), sempre uma constante:
         * não aloca. Tipos raros caem em `*_other`.
         */
        fun category(frame: ByteArray, offset: Int, length: Int): String {
            if (length < 14) return "runt"
            return when (u16(frame, offset + 12)) {
                0x86DD -> ipv6Category(frame, offset + 14, offset + length)
                0x0800 -> "ipv4"
                0x0806 -> "arp"
                else -> "eth_other"
            }
        }

        private fun ipv6Category(bytes: ByteArray, offset: Int, end: Int): String {
            if (end < offset + 40 || (bytes[offset].toInt() and 0xF0) != 0x60) return "ipv6_bad"
            val payload = offset + 40
            return when (bytes[offset + 6].toInt() and 0xFF) {
                58 -> when (if (end > payload) bytes[payload].toInt() and 0xFF else -1) {
                    128 -> "icmp6_echo_req"
                    129 -> "icmp6_echo_reply"
                    133 -> "icmp6_rs"
                    134 -> "icmp6_ra"
                    135 -> "icmp6_ns"
                    136 -> "icmp6_na"
                    143 -> "icmp6_mld2"
                    else -> "icmp6_other"
                }
                6 -> if (end < payload + 14) "tcp_short" else "tcp"
                17 -> if (end < payload + 4) "udp_short" else "udp"
                0 -> "ipv6_hopbyhop"
                else -> "ipv6_other"
            }
        }

        /** Descrição curta de um quadro Ethernet; a primeira palavra é a categoria dos contadores. */
        fun describe(frame: ByteArray): String {
            if (frame.size < 14) return "runt len=${frame.size}"
            val etherType = u16(frame, 12)
            val multicast = (frame[0].toInt() and 1) != 0
            val dst = if (multicast) "mcast" else "ucast"
            return when (etherType) {
                0x86DD -> "${describeIpv6(frame, 14)} dst=$dst len=${frame.size}"
                0x0800 -> "ipv4 dst=$dst len=${frame.size}"
                0x0806 -> "arp dst=$dst len=${frame.size}"
                else -> "eth_0x%04x dst=$dst len=${frame.size}".format(etherType)
            }
        }

        /** IPv6 a partir de [offset]; cabeçalhos de extensão não são seguidos (NCM do iPhone não usa). */
        fun describeIpv6(bytes: ByteArray, offset: Int): String {
            if (bytes.size < offset + 40 || (bytes[offset].toInt() and 0xF0) != 0x60) return "ipv6_bad"
            val next = bytes[offset + 6].toInt() and 0xFF
            val payload = offset + 40
            return when (next) {
                58 -> {
                    val type = if (bytes.size > payload) bytes[payload].toInt() and 0xFF else -1
                    "icmp6_${icmpName(type)}"
                }
                6 -> {
                    if (bytes.size < payload + 14) return "tcp_short"
                    val src = u16(bytes, payload)
                    val dst = u16(bytes, payload + 2)
                    val flags = bytes[payload + 13].toInt() and 0x3F
                    "tcp $src>$dst ${tcpFlags(flags)}"
                }
                17 -> {
                    if (bytes.size < payload + 4) return "udp_short"
                    "udp ${u16(bytes, payload)}>${u16(bytes, payload + 2)}"
                }
                0 -> "ipv6_hopbyhop"
                else -> "ipv6_next$next"
            }
        }

        private fun icmpName(type: Int) = when (type) {
            128 -> "echo_req"
            129 -> "echo_reply"
            133 -> "rs"
            134 -> "ra"
            135 -> "ns"
            136 -> "na"
            143 -> "mld2"
            else -> "type$type"
        }

        private fun tcpFlags(flags: Int) = buildString {
            if (flags and 0x02 != 0) append('S')
            if (flags and 0x10 != 0) append('A')
            if (flags and 0x08 != 0) append('P')
            if (flags and 0x01 != 0) append('F')
            if (flags and 0x04 != 0) append('R')
        }.ifEmpty { "-" }

        private fun u16(bytes: ByteArray, offset: Int) =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }
}
