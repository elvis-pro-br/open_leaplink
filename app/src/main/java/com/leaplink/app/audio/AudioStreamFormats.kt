package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O formato que o celular mandou em cada canal de áudio desta projeção (taxa e
 * canais), para as informações da conexão no painel do motorista. Fica o último
 * visto de cada canal até o player ser liberado: a navegação fala e para, e o
 * painel ainda mostra como ela chega.
 */
object AudioStreamFormats {
    data class Format(val sampleRate: Int, val channels: Int)

    private val formatsMutable = MutableStateFlow<Map<AudioPurpose, Format>>(emptyMap())
    val formats: StateFlow<Map<AudioPurpose, Format>> = formatsMutable.asStateFlow()

    fun started(purpose: AudioPurpose, sampleRate: Int, channels: Int) {
        val format = Format(sampleRate, channels)
        if (formatsMutable.value[purpose] != format) formatsMutable.value = formatsMutable.value + (purpose to format)
    }

    fun clear() {
        formatsMutable.value = emptyMap()
    }

    /** "48 kHz estéreo", "16 kHz mono". */
    fun describe(format: Format): String {
        val khz = format.sampleRate / 1000.0
        val rate = if (format.sampleRate % 1000 == 0) "${format.sampleRate / 1000}" else "%.1f".format(java.util.Locale.forLanguageTag("pt-BR"), khz)
        val layout = when (format.channels) {
            1 -> "mono"
            2 -> "estéreo"
            else -> "${format.channels} canais"
        }
        return "$rate kHz $layout"
    }
}
