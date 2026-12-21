package com.leaplink.app.transport.aasdk

import com.leaplink.app.transport.usb.carplay.airplay.StartupStabilityGate

/**
 * Portão de estabilidade do começo do Android Auto sem fio (pedido do dono, 25/10/2026),
 * no modelo do [StartupStabilityGate] do CarPlay sem fio: do primeiro pacote em diante a
 * chegada é medida e o vídeo e a música são descartados até um dos dois passar
 * [StartupStabilityGate.STABLE_MS] sem perda. Liberado, fica liberado até o fim da sessão
 * nativa. Nenhum tamanho de buffer muda.
 *
 * Diferenças do CarPlay, todas por causa do transporte:
 * - O AA vem por TCP: não falta pacote nem chega fora de ordem (o TCP retransmite e ordena),
 *   então perda aqui é só travada — um intervalo de chegada de [VIDEO_STALL_MS] ou
 *   [MUSIC_STALL_MS] ou mais.
 * - O portão é um só para a projeção: o fluxo que firmar primeiro libera os dois. O canal de
 *   música do AA só abre quando algo toca; sem isso, a primeira música minutos depois perderia
 *   1,5 s do começo com a rede já firme.
 * - Entre o fim e o reinício da música ([musicStopped]) o silêncio não conta como travada.
 * - Nada chega ao [com.leaplink.app.session.SessionManager] antes de liberar, nem o SPS/PPS: o
 *   vigia de vídeo parado contaria o primeiro quadro e, 7 s depois, forçaria uma reconexão. O
 *   [AasdkSession] guarda a última config do codec e a entrega na liberação. O decoder novo espera
 *   um quadro-chave; se algum quadro foi descartado, [onKeyframeNeeded] pede um IDR novo ao celular.
 *
 * Se a rede nunca firmar, [StartupStabilityGate.MAX_WAIT_MS] libera assim mesmo.
 */
class AaWirelessStartupGate(
    private val onDiagnostic: (String) -> Unit,
    private val onKeyframeNeeded: () -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private class Lane(val label: String, val stallMs: Long) {
        var seen = false
        var lastNanos = 0L
        var stableSinceNanos = 0L
        var losses = 0
        var discarded = 0
    }

    private val video = Lane("video", VIDEO_STALL_MS)
    private val music = Lane("audio media", MUSIC_STALL_MS)
    private var started = false
    private var startNanos = 0L

    @Volatile var released = false
        private set

    /** Um quadro de vídeo chegou. `true`: entregar. */
    fun admitVideo(arrivalNanos: Long = nowNanos()): Boolean {
        if (released) return true
        val (admit, needKeyframe) = synchronized(this) { admitLocked(video, arrivalNanos) }
        if (needKeyframe) onKeyframeNeeded()
        return admit
    }

    /** Um pacote de música (AudioPurpose.MEDIA) chegou. `true`: entregar. */
    fun admitMusic(arrivalNanos: Long = nowNanos()): Boolean {
        if (released) return true
        val (admit, needKeyframe) = synchronized(this) { admitLocked(music, arrivalNanos) }
        if (needKeyframe) onKeyframeNeeded()
        return admit
    }

    /** O celular fechou o fluxo de música: o próximo pacote começa uma medida nova. */
    @Synchronized fun musicStopped() {
        music.seen = false
    }

    /** Devolve (entregar, pedir quadro-chave). Chamar com o monitor. */
    private fun admitLocked(lane: Lane, arrivalNanos: Long): Pair<Boolean, Boolean> {
        if (released) return true to false
        if (!started) {
            started = true
            startNanos = arrivalNanos
            onDiagnostic("Startup gate AA medindo: libera com ${StartupStabilityGate.STABLE_MS} ms sem perda " +
                "(teto ${StartupStabilityGate.MAX_WAIT_MS} ms)")
        }
        if (!lane.seen) {
            lane.seen = true
            lane.stableSinceNanos = arrivalNanos
        } else if (arrivalNanos - lane.lastNanos >= lane.stallMs * 1_000_000L) {
            lane.stableSinceNanos = arrivalNanos
            lane.losses++
        }
        lane.lastNanos = arrivalNanos
        val stable = arrivalNanos - lane.stableSinceNanos >= StartupStabilityGate.STABLE_MS * 1_000_000L
        val timedOut = arrivalNanos - startNanos >= StartupStabilityGate.MAX_WAIT_MS * 1_000_000L
        if (!stable && !timedOut) {
            lane.discarded++
            return false to false
        }
        released = true
        onDiagnostic("Startup gate AA liberado motivo=${if (stable) "estavel" else "teto"} por=${lane.label} " +
            "esperaMs=${(arrivalNanos - startNanos) / 1_000_000} " +
            "video(perdas=${video.losses} descartados=${video.discarded}) " +
            "musica(perdas=${music.losses} descartados=${music.discarded})")
        return true to (video.discarded > 0)
    }

    companion object {
        /**
         * O vídeo do AA só vem quando a tela muda. Na telemetria do C10 (22–24/10) o intervalo
         * entre quadros teve mediana de 72 ms e p90 de 310 ms; 1,5 s é travada de rede.
         */
        const val VIDEO_STALL_MS = 1_500L
        /** A música chega em fluxo contínuo enquanto toca; o mesmo limite do CarPlay sem fio. */
        const val MUSIC_STALL_MS = StartupStabilityGate.AUDIO_STALL_MS
    }
}
