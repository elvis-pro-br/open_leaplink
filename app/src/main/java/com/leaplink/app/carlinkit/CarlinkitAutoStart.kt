package com.leaplink.app.carlinkit

import com.leaplink.app.session.ProjectionArbiter

/**
 * Quando a sessão do dongle pode começar numa varredura do barramento.
 *
 * Separado para teste: é a regra de prioridade do nativo no tempo, não só no
 * instante.
 */
internal object CarlinkitAutoStart {

    /** Espera entre uma sessão que caiu e a próxima tentativa. */
    const val RETRY_AFTER_FAILURE_MS = 5_000L

    /**
     * Depois de ver um celular no cabo da central (ou de o usuário escolher um),
     * o dongle não religa sozinho por este tempo.
     *
     * Na troca para modo acessório (AOA) o celular **some do barramento** por
     * cerca de um segundo antes de voltar como acessório. Olhando só o instante,
     * o dongle via o cabo vazio, religava e chamava o iPhone sem fio no meio da
     * conexão do Android Auto (visto no emulador em 13/10/2026, 15:29:38–39).
     */
    const val NATIVE_GRACE_MS = 15_000L

    /**
     * @param chosenByUser o usuário tocou no dongle: a carência do nativo e a
     *        projeção de outro protocolo não valem (ele já pediu para trocar).
     */
    fun allowed(
        now: Long,
        chosenByUser: Boolean,
        failedAt: Long,
        nativeSeenAt: Long,
        holder: ProjectionArbiter.Owner?,
    ): Boolean {
        if (failedAt != 0L && now - failedAt < RETRY_AFTER_FAILURE_MS) return false
        if (chosenByUser) return true
        if (nativeSeenAt != 0L && now - nativeSeenAt < NATIVE_GRACE_MS) return false
        // Com outro protocolo projetando, pedir a tela do Carlinkit cobriria a dele.
        return holder == null || holder == ProjectionArbiter.Owner.CARLINKIT
    }
}
