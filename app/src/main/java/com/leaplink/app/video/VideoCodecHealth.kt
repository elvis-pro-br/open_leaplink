package com.leaplink.app.video

import android.media.MediaCodec
import android.os.SystemClock
import com.leaplink.app.diagnostics.DiagnosticLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * O decodificador de vídeo de hardware da central (Qualcomm `c2.qti.*`) pode travar: no
 * C10 (24/10/2026, teste99) um `stop()` nunca respondeu, o Android abortou o app ao
 * parar o decodificador do painel e, até reiniciar a central, todo decodificador novo
 * falhava ao iniciar (`start exceeded timeout`), sem imagem nenhuma.
 *
 * Aqui ficam as duas proteções comuns ao vídeo principal e ao mapa do painel:
 * - [release]: libera numa thread à parte, com prazo, e sem o `stop()` antes. O Android 11
 *   aborta o processo quando o decodificador relata erro no meio de um `stop()` seguido
 *   de `release()` (`postPendingRepliesAndDeferredMessages … kWhatError:STOPPING`); o
 *   `release()` sozinho já para o decodificador e não passa por esse caminho.
 * - [wedged]: depois de um travamento, o hardware não é mais usado nesta execução do app
 *   (só o decodificador de software) e a tela pede para reiniciar a central.
 */
object VideoCodecHealth {
    private val wedgedMutable = MutableStateFlow(false)
    /** O decodificador de hardware deixou de responder nesta execução do app. */
    val wedged: StateFlow<Boolean> = wedgedMutable.asStateFlow()

    /** Prazo para o decodificador ser liberado; normal é bem abaixo de 100 ms. */
    const val RELEASE_TIMEOUT_MS = 2_500L

    /** Um `configure`/`start` que falha depois disto é o hardware sem responder, não uma recusa. */
    const val START_STALL_MS = 2_000L

    fun isHardware(codecName: String): Boolean =
        codecName.startsWith("c2.qti.") || codecName.startsWith("OMX.qcom.")

    /**
     * Libera [codec] em outra thread e espera até [timeoutMs]. Sem resposta, marca o
     * hardware como travado e segue: a thread fica presa no decodificador, mas quem
     * chamou (a sessão, a tela) não.
     *
     * @return `true` se o decodificador foi liberado no prazo.
     */
    fun release(codec: MediaCodec, label: String, timeoutMs: Long = RELEASE_TIMEOUT_MS): Boolean {
        val done = CountDownLatch(1)
        val startedMs = SystemClock.elapsedRealtime()
        Thread({
            try {
                codec.release()
            } catch (_: Throwable) {
            } finally {
                done.countDown()
            }
        }, "codec-release").apply { isDaemon = true }.start()
        val released = try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedMs
        if (!released) {
            markWedged("$label: liberação sem resposta em ${timeoutMs} ms")
        } else if (elapsedMs >= 1_000L) {
            DiagnosticLog.w("video", "$label: liberação do decodificador demorou ${elapsedMs} ms")
        }
        return released
    }

    /** Só para testes: volta ao estado de uma execução nova. */
    internal fun resetForTest() {
        wedgedMutable.value = false
    }

    fun markWedged(reason: String) {
        if (wedgedMutable.value) return
        wedgedMutable.value = true
        DiagnosticLog.e("video", "Decodificador de hardware travado ($reason); só o de software até reiniciar a central")
    }
}
