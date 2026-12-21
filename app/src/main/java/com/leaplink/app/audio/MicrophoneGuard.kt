package com.leaplink.app.audio

import android.os.SystemClock
import com.leaplink.app.diagnostics.OalLog

/**
 * Não insiste no microfone quando o serviço de áudio da central está travando.
 *
 * No carro (16/10 10:48:35), abrir o microfone para uma ligação do Carlinkit
 * travou o `audioserver` da central por 6 s, e ele foi derrubado. Depois disso
 * ele caiu a cada ~11 s por mais de 3 minutos, e o dongle pedia o microfone de
 * novo a cada 4 s. Uma central nesse estado fica lenta, perde o volante e, com
 * quedas seguidas, pode entrar na recuperação do sistema.
 *
 * Abrir o microfone que demora mais de [SLOW_OPEN_MS], ou que falha, suspende
 * as aberturas seguintes por [PAUSE_MS]. Vale para o AA e para o Carlinkit
 * ([MicCaptureManager]).
 */
object MicrophoneGuard {
    private const val TAG = "MicrophoneGuard"
    const val SLOW_OPEN_MS = 2_000L
    const val PAUSE_MS = 60_000L

    @Volatile private var pausedUntil = 0L
    @Volatile private var lastReason = ""

    /** Por que não abrir agora, ou `null` se pode. */
    fun blockedReason(now: Long = SystemClock.elapsedRealtime()): String? =
        if (now < pausedUntil) "$lastReason; volta em ${(pausedUntil - now) / 1000}s" else null

    /** Mede a abertura feita por [open] e suspende as próximas se ela travou ou falhou. */
    fun <T> measure(label: String, open: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        val result = try {
            open()
        } catch (error: Exception) {
            trip("$label: abertura falhou (${error.javaClass.simpleName})")
            throw error
        }
        val tookMs = SystemClock.elapsedRealtime() - start
        if (tookMs > SLOW_OPEN_MS) trip("$label: abertura levou ${tookMs}ms")
        return result
    }

    fun trip(reason: String, now: Long = SystemClock.elapsedRealtime()) {
        lastReason = reason
        pausedUntil = now + PAUSE_MS
        OalLog.w(TAG, "microfone suspenso por ${PAUSE_MS / 1000}s: $reason (serviço de áudio da central instável)")
    }

    internal fun resetForTest() {
        pausedUntil = 0L
        lastReason = ""
    }
}
