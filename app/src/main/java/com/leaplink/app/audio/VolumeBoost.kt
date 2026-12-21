package com.leaplink.app.audio

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Reforço de volume" (aba Geral): ganho no áudio que o LeapLink toca, para quem acha a
 * central baixa (26/10/2026). Vale para tudo o que passa pelo tocador do app — Android
 * Auto, CarPlay e AutoKit — exceto ligações: amplificar a voz da chamada atrapalha o
 * cancelamento de eco do microfone.
 *
 * O `AudioTrack.setVolume` não passa de 1,0, então o ganho vem do [LoudnessEnhancer] do
 * Android, preso à sessão de cada `AudioTrack`, que tem limitador próprio e não estoura
 * os picos. O teto continua sendo o do amplificador da central: o reforço deixa cada
 * ponto do botão de volume mais alto, não passa do máximo.
 */
object VolumeBoost {
    /** As opções da aba Geral, em dB. */
    val OPTIONS_DB = listOf(0, 3, 6, 9)

    private const val PREFS = "audio_boost"
    private const val KEY_DB = "boost_db"

    private val dbMutable = MutableStateFlow(0)
    /** O reforço escolhido, em dB; 0 = desligado. */
    val db: StateFlow<Int> = dbMutable.asStateFlow()

    /** Os reforços presos aos `AudioTrack` abertos, para valer na hora quando a opção muda. */
    private val live = mutableMapOf<Int, LoudnessEnhancer>()

    fun init(context: Context) {
        val saved = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_DB, 0)
        dbMutable.value = saved.takeIf { it in OPTIONS_DB } ?: 0
    }

    fun set(context: Context, value: Int) {
        val db = value.takeIf { it in OPTIONS_DB } ?: 0
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_DB, db).apply()
        dbMutable.value = db
        val updated = synchronized(live) { live.values.map { runCatching { apply(it, db) }.isSuccess } }
        DiagnosticLog.i("audio", "Reforço de volume: ${if (db == 0) "desligado" else "+$db dB"} " +
            "(${updated.count { it }} de ${updated.size} sessões abertas atualizadas)")
    }

    fun appliesTo(purpose: AudioPurpose): Boolean = purpose != AudioPurpose.PHONE_CALL

    /**
     * Prende o reforço à sessão de áudio [sessionId], mesmo desligado: assim a opção vale
     * na hora, sem recriar o `AudioTrack`. Uma central que não aceite o efeito só fica sem
     * reforço, e o log diz.
     */
    fun attach(sessionId: Int, purpose: AudioPurpose) {
        if (!appliesTo(purpose) || sessionId == 0) return
        val enhancer = try {
            LoudnessEnhancer(sessionId)
        } catch (error: Throwable) {
            DiagnosticLog.w("audio", "Reforço de volume indisponível purpose=$purpose: ${error.javaClass.simpleName}")
            return
        }
        val db = dbMutable.value
        runCatching { apply(enhancer, db) }.onFailure {
            DiagnosticLog.w("audio", "Reforço de volume recusado purpose=$purpose: ${it.javaClass.simpleName}")
            runCatching { enhancer.release() }
            return
        }
        synchronized(live) { live.put(sessionId, enhancer) }?.let { runCatching { it.release() } }
        if (db > 0) DiagnosticLog.i("audio", "Reforço de volume +$db dB purpose=$purpose")
    }

    fun detach(sessionId: Int) {
        synchronized(live) { live.remove(sessionId) }?.let { runCatching { it.release() } }
    }

    private fun apply(enhancer: LoudnessEnhancer, db: Int) {
        enhancer.setTargetGain(db * 100) // em milibéis
        enhancer.enabled = db > 0
    }
}
