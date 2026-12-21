package com.leaplink.app.video

enum class SurfaceRecoveryAction {
    KEEP_LIVE_CODEC,
    RECONFIGURE_WITH_CACHED_IDR,
    RESTART_SESSION,
}

/** O que fazer com o codec vivo quando a tela volta (superfície trocada no lugar). */
enum class LiveSwapResume {
    /** Nada se perdeu enquanto a tela estava fora: segue desenhando. */
    RESUME,

    /** CarPlay: segue, e o forceKeyFrame do iPhone repõe a referência. */
    RESUME_AND_REQUEST_KEYFRAME,

    /**
     * Android Auto com quadros descartados e um IDR guardado da ausência: mostra esse
     * IDR (imagem limpa, um pouco velha) e congela até o celular mandar um novo.
     */
    REPLAY_PAUSED_IDR_AND_WAIT,

    /**
     * Android Auto com quadros descartados e sem IDR guardado: não desenha nada até o
     * próximo IDR. Os quadros P que chegam apontam para referências que o codec nunca
     * recebeu, e desenhá-los é a tela verde da volta da ré (C10, 20/10/2026).
     */
    BLANK_UNTIL_IDR,
}

/** Chooses the least disruptive recovery that can produce a picture. */
object SurfaceRecoveryPolicy {
    fun afterLiveSwap(
        strictReferenceChain: Boolean,
        framesDroppedWhilePaused: Int,
        hasIdrFromPause: Boolean,
    ): LiveSwapResume = when {
        strictReferenceChain -> LiveSwapResume.RESUME_AND_REQUEST_KEYFRAME
        framesDroppedWhilePaused == 0 -> LiveSwapResume.RESUME
        hasIdrFromPause -> LiveSwapResume.REPLAY_PAUSED_IDR_AND_WAIT
        else -> LiveSwapResume.BLANK_UNTIL_IDR
    }

    fun afterSwap(
        swapSucceeded: Boolean,
        hasCachedRealIdr: Boolean,
    ): SurfaceRecoveryAction = when {
        swapSucceeded -> SurfaceRecoveryAction.KEEP_LIVE_CODEC
        hasCachedRealIdr -> SurfaceRecoveryAction.RECONFIGURE_WITH_CACHED_IDR
        else -> SurfaceRecoveryAction.RESTART_SESSION
    }
}
