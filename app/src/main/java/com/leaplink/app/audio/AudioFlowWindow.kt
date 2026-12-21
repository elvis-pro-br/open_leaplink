package com.leaplink.app.audio

import java.util.ArrayDeque

/**
 * Telemetria do acumulador: os últimos [capacitySeconds] segundos **com áudio**,
 * um registro por segundo, despejados de uma vez quando o fluxo para (12/10/2026).
 * Segundos sem nada (sem chegada, sem consumo, acumulador vazio) não entram, para
 * a janela não se encher de silêncio nem gerar ruído no log.
 *
 * Por segundo, tudo em ms de som: chegou (in), tocou (out), nível do acumulador
 * no fim do segundo (fila + AudioTrack) com mínimo e máximo vistos a cada escrita,
 * descartado (d) e se houve novo acúmulo (R).
 */
internal class AudioFlowWindow(
    private val bytesPerSecond: Long,
    private val capacitySeconds: Int = 120,
    /** Publica cada segundo em [com.leaplink.app.diagnostics.LiveQuality] (só a música). */
    private val publishLive: Boolean = false,
) {
    private class Sample(
        val inMs: Int,
        val outMs: Int,
        val levelMs: Int,
        val minMs: Int,
        val maxMs: Int,
        val dropMs: Int,
        val rebuffer: Boolean,
    )

    private val lock = Any()
    private val samples = ArrayDeque<Sample>()
    private var inBytes = 0L
    private var dropBytes = 0L
    private var minLevel = Long.MAX_VALUE
    private var maxLevel = -1L
    private var rebuffered = false

    fun recordIn(bytes: Int) = synchronized(lock) { inBytes += bytes }

    fun recordDrop(bytes: Int) = synchronized(lock) { dropBytes += bytes }

    fun recordRebuffer() = synchronized(lock) { rebuffered = true }

    fun recordLevel(levelBytes: Long) = synchronized(lock) {
        if (levelBytes < minLevel) minLevel = levelBytes
        if (levelBytes > maxLevel) maxLevel = levelBytes
    }

    /** Fecha o segundo: [playedBytes] consumidos pelo AudioTrack, [levelBytes] guardados agora. */
    fun tick(playedBytes: Long, levelBytes: Long) = synchronized(lock) {
        val hasAudio = inBytes > 0 || playedBytes > 0 || levelBytes > 0 || dropBytes > 0
        if (publishLive && hasAudio) {
            com.leaplink.app.diagnostics.LiveQuality.media(ms(levelBytes), rebuffered, ms(dropBytes))
        }
        if (hasAudio) {
            samples.addLast(Sample(
                inMs = ms(inBytes),
                outMs = ms(playedBytes),
                levelMs = ms(levelBytes),
                minMs = ms(if (maxLevel < 0) levelBytes else minOf(minLevel, levelBytes)),
                maxMs = ms(maxOf(maxLevel, levelBytes)),
                dropMs = ms(dropBytes),
                rebuffer = rebuffered,
            ))
            while (samples.size > capacitySeconds) samples.removeFirst()
        }
        inBytes = 0
        dropBytes = 0
        minLevel = Long.MAX_VALUE
        maxLevel = -1
        rebuffered = false
    }

    /**
     * Linhas para o log (cabeçalho + 30 s por linha) e esvazia a janela.
     * Vazio se não houve áudio desde o último despejo.
     */
    fun drainLines(header: String): List<String> = synchronized(lock) {
        if (samples.isEmpty()) return@synchronized emptyList()
        val all = samples.toList()
        samples.clear()
        val totalIn = all.sumOf { it.inMs.toLong() }
        val totalOut = all.sumOf { it.outMs.toLong() }
        val totalDrop = all.sumOf { it.dropMs.toLong() }
        val lines = mutableListOf(
            "$header seconds=${all.size} inMs=$totalIn outMs=$totalOut dropMs=$totalDrop " +
                "levelMin=${all.minOf { it.minMs }} levelMax=${all.maxOf { it.maxMs }} " +
                "rebuffers=${all.count { it.rebuffer }} fmt=in/out/nivel(min-max)[dDrop][R]"
        )
        all.chunked(30).forEachIndexed { index, chunk ->
            lines += "audio window ${index * 30 + 1}-${index * 30 + chunk.size}: " +
                chunk.joinToString(" ") { s ->
                    buildString {
                        append(s.inMs).append('/').append(s.outMs).append('/').append(s.levelMs)
                        append('(').append(s.minMs).append('-').append(s.maxMs).append(')')
                        if (s.dropMs > 0) append('d').append(s.dropMs)
                        if (s.rebuffer) append('R')
                    }
                }
        }
        lines
    }

    private fun ms(bytes: Long): Int =
        if (bytesPerSecond <= 0) 0 else (bytes.coerceAtLeast(0) * 1000L / bytesPerSecond).toInt()
}
