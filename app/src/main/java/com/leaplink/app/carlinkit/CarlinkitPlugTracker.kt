package com.leaplink.app.carlinkit

/**
 * Diz quando o dongle foi plugado de novo — e quando só reenumerou.
 *
 * Sem host mandando batimento, o watchdog do firmware reinicia o USB do dongle a
 * cada ~12 s, para sempre: ele sai e volta ao barramento com outro `deviceName`
 * (visto no emulador em 13/10/2026, ausências de 2 a 4 s). Cada volta não pode
 * contar como plugada nova, senão a sondagem roda em laço. Plugada nova é
 * ausência maior que [newPlugAbsenceMs] — o cabo puxado de verdade.
 */
internal class CarlinkitPlugTracker(
    private val newPlugAbsenceMs: Long = NEW_PLUG_ABSENCE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A sondagem automática já rodou nesta plugada. */
    @Volatile var probed = false

    /** Desde quando o dongle está fora do barramento; `null` = presente. */
    @Volatile private var absentSince: Long? = null

    fun absent() {
        if (absentSince == null) absentSince = clock()
    }

    /** O dongle está no barramento. Depois de uma ausência longa, é plugada nova. */
    fun present() {
        val since = absentSince ?: return
        absentSince = null
        if (clock() - since >= newPlugAbsenceMs) probed = false
    }

    companion object {
        const val NEW_PLUG_ABSENCE_MS = 15_000L
    }
}
