package com.leaplink.app.transport.usb.carplay.iap2

/**
 * O canal anunciado ao iPhone no `0x5703` quando a central não deixa ler o canal real do
 * hotspot (C10: nl80211 errno 13, WEXT errno 95, sem callback antes do Android 13).
 *
 * Até 28/10/2026 cada tentativa recriava o hotspot — e o Android sorteava outro canal — com
 * um palpite novo: no carro do Rafael foram 10 tentativas e 11 minutos até acertar. Agora,
 * no **mesmo** hotspot (o canal real fica parado):
 *
 * - tentativa 0: canal 0 (automático), por [firstWaitMillis] — se o iPhone aceitar, acabou
 *   a adivinhação;
 * - tentativas 1, 2, …: um canal válido por vez ([guesses], em rodízio, [rounds] voltas), a
 *   cada [nextWaitMillis], reenviando o `0x5703`.
 *
 * Para quando o iPhone aparece na rede ([settle]). Puro, sem relógio próprio: quem chama passa
 * o tempo em ms.
 */
class Iap2WifiChannelPlan(
    guesses: List<Int>,
    rounds: Int = DEFAULT_ROUNDS,
    val firstWaitMillis: Long = FIRST_WAIT_MS,
    val nextWaitMillis: Long = NEXT_WAIT_MS,
) {
    init {
        require(guesses.isNotEmpty() && guesses.all { it in 1..0xff }) { "palpites de canal válidos" }
        require(rounds >= 1)
    }

    /** Canal de cada tentativa: 0 primeiro, depois os palpites em rodízio. */
    val steps: List<Int> = listOf(0) + List(rounds) { guesses }.flatten()

    /** Tentativa atual, contando da 0. */
    var attempt = 0
        private set
    val channel: Int get() = steps[attempt]

    private var stepStartedMs = -1L
    private var firstSentMs = -1L

    /** O iPhone apareceu na rede: o plano não troca mais o canal. */
    var settled = false
        private set

    val started: Boolean get() = stepStartedMs >= 0
    val active: Boolean get() = started && !settled

    /** O primeiro `0x5703` saiu (tentativa 0). Idempotente. */
    fun start(nowMs: Long) {
        if (started) return
        stepStartedMs = nowMs
        firstSentMs = nowMs
    }

    /** Quanto falta para a próxima troca; `null` sem próxima (plano parado ou na última). */
    fun millisUntilNext(nowMs: Long): Long? {
        if (!active || attempt >= steps.lastIndex) return null
        val wait = if (attempt == 0) firstWaitMillis else nextWaitMillis
        return (stepStartedMs + wait - nowMs).coerceAtLeast(0)
    }

    /** Passa à próxima tentativa se o prazo da atual venceu. `true` = trocou o canal. */
    fun advanceIfDue(nowMs: Long): Boolean {
        val remaining = millisUntilNext(nowMs) ?: return false
        if (remaining > 0) return false
        attempt++
        stepStartedMs = nowMs
        return true
    }

    fun settle() {
        settled = true
    }

    /** Tempo desde o primeiro `0x5703`. */
    fun elapsedMillis(nowMs: Long): Long = if (firstSentMs < 0) 0 else nowMs - firstSentMs

    /** Do primeiro `0x5703` ao fim da última tentativa. */
    val totalMillis: Long get() = firstWaitMillis + nextWaitMillis * (steps.size - 1)

    companion object {
        const val FIRST_WAIT_MS = 30_000L
        const val NEXT_WAIT_MS = 15_000L
        /** Duas voltas por 1/6/11: um canal real fora deles ainda cai na recriação do hotspot. */
        const val DEFAULT_ROUNDS = 2

        /** Os canais de 2,4 GHz que não se sobrepõem, começando por [first]. */
        fun guessesStartingAt(first: Int, channels: List<Int> = listOf(1, 6, 11)): List<Int> {
            val index = channels.indexOf(first).coerceAtLeast(0)
            return channels.drop(index) + channels.take(index)
        }
    }
}
