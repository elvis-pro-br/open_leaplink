package com.leaplink.app.audio

import android.content.Context

/**
 * WCP music has a fixed ceiling and an independent playback target.
 *
 * O iPhone declara `audioLatencyMs=1000` no fluxo de música sem fio (102): é a
 * folga que ele espera do receptor, e a que dá tempo de pedir de novo um pacote
 * perdido. Com 700 ms, as pausas de 0,5 a 1,2 s do Wi-Fi Direct esvaziavam o
 * buffer (carro, 15/10). Siri, navegação e ligação usam outros fluxos e não mudam.
 *
 * Depois de uma pausa de ~1,2 s o iPhone manda o atrasado de uma vez. Com o teto
 * de 1500 ms esse lote não cabia e 0,4 a 0,5 s de música eram descartados a cada
 * esvaziamento (teste31, carro, 16/10). O teto de [MAX_PENDING_MS] guarda o lote:
 * o atraso fica maior até a próxima pausa da música, e a próxima pausa de rede
 * encontra mais reserva.
 */
object CarPlayWirelessAudioSettings {
    /**
     * 29/10/2026 (pedido do dono): 3000 ms, o alvo máximo mais 1 s de travada. A travada da
     * coleta de lixo do C10 (até 983 ms) também para o sem fio; com o teto de 1000 ms o lote
     * que chega depois dela não cabia e era descartado.
     */
    const val MAX_PENDING_MS = 3000
    /**
     * Máximo (1300 ms) por padrão desde 17/10/2026: no teste34 (carro) a reinstalação
     * voltou ao Médio e a música secou três vezes em 9 min; com 1300 ms, nenhuma vez
     * em quase 12 min, com rede parecida.
     *
     * Teste de 23/10/2026 (pedido do dono, branch teste/tolerancia-1500ms): alvos de
     * 400/600/800 ms (Baixo/Médio/Alto) com o teto de [MAX_PENDING_MS] intacto; padrão
     * no Médio (600) desde o mesmo dia.
     *
     * 25/10/2026 (pedido do dono): alvos de 300/500/700 ms, padrão no Baixo (300), e o
     * teto de [MAX_PENDING_MS] encurtado para 1000 ms. Um alvo salvo de antes cai no mais
     * próximo (800 → 700, 600 → 500, 400 → 300).
     *
     * Ainda 25/10/2026 (pedido do dono, em teste): padrão no Médio (500), igual ao AA sem
     * fio ([AndroidAutoWirelessAudioSettings]).
     *
     * 29/10/2026 (pedido do dono, bancada com travadas de 1 s): alvos de 500/1000/1500/2000 ms,
     * padrão no Médio (1000), que é também a folga que o iPhone declara (`audioLatencyMs=1000`).
     * Chave nova: todos começam no padrão novo.
     */
    const val DEFAULT_TARGET_MS = 1000
    /**
     * Quanto acumular para voltar a tocar depois de secar. O alvo inteiro (1000 ou
     * 1300 ms) somava mais um silêncio à pausa da rede; o que estava atrasado chega
     * logo em seguida e recompõe a reserva.
     */
    const val RESUME_MS = 300
    /**
     * Depois de secar, por [CATCH_UP_WINDOW_MS], o que passar do alvo mais
     * [CATCH_UP_SLACK_MS] é pulado do começo da fila, junto da pausa que já se ouviu.
     * No teste32 (carro, 16/10) o atraso guardado ficava no teto de 2,5 s e, depois
     * de quedas de 2,7 e 2,8 s do link, o lote seguinte não coube: 0,7 e 2,1 s foram
     * descartados mais tarde, no meio da música, além de cliques com a fila no teto.
     */
    const val CATCH_UP_WINDOW_MS = 4000
    const val CATCH_UP_SLACK_MS = 300
    val OPTIONS = listOf(500 to "Baixo", 1000 to "Médio", 1500 to "Alto", 2000 to "Máximo")
    @Volatile var targetMs = DEFAULT_TARGET_MS
        private set
    private var context: Context? = null
    fun init(context: Context) {
        this.context = context.applicationContext
        // media_cap_ms described the old ceiling, and v2 kept 500/700/900. Start at
        // the default instead of carrying an old value below what the iPhone asks.
        targetMs = sanitize(this.context!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(TARGET_KEY, DEFAULT_TARGET_MS))
    }
    fun update(ms: Int) {
        targetMs = sanitize(ms)
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putInt(TARGET_KEY, targetMs)?.apply()
    }
    internal fun sanitize(ms: Int): Int = OPTIONS.minBy { kotlin.math.abs(it.first.toLong() - ms) }.first
    private const val PREFS = "carplay_wireless_audio"
    private const val TARGET_KEY = "media_target_ms_v5"
}
