package com.leaplink.app.audio

/**
 * Quem decide se a música da projeção tem prioridade sobre outra fonte do carro
 * (música Bluetooth, rádio DAB) e quem pausa a música no telefone.
 *
 * C10, 20/10/2026: um segundo telefone ligou o A2DP durante o CarPlay sem fio, o
 * Bluetooth levou o foco de áudio e a música da projeção sumiu sem voltar. Agora,
 * com a regra valendo, a música do telefone pausa quando outra fonte entra e, quando
 * o usuário dá play de novo, a projeção pede o foco de volta (o Android pausa a outra).
 */
interface MediaPriority {
    /**
     * A regra vale agora: a projeção leva o som pelo app (CarPlay por cabo ou sem fio
     * com áudio pelo Wi-Fi, Android Auto por cabo) e o LeapLink está na tela.
     */
    fun applies(): Boolean

    /** Pede ao telefone que pause a música (pausa, não alterna). `false` se não deu. */
    fun pausePhone(): Boolean

    /** Uma linha para a telemetria: transporte e se o app está na tela. */
    fun describe(): String
}
