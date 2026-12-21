package com.leaplink.app.carlinkit.media

import com.leaplink.app.audio.AudioFrame
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.AudioPurpose
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Comandos de áudio do dongle (o byte depois do cabeçalho de 12 bytes). */
enum class AudioCommand(val id: Int) {
    OUTPUT_START(1),
    OUTPUT_STOP(2),
    INPUT_CONFIG(3),
    PHONECALL_START(4),
    PHONECALL_STOP(5),
    NAVI_START(6),
    NAVI_STOP(7),
    SIRI_START(8),
    SIRI_STOP(9),
    MEDIA_START(10),
    MEDIA_STOP(11),
    ALERT_START(12),
    ALERT_STOP(13),
    INCOMING_CALL_INIT(14),
    TBT_START(15),
    NAVI_COMPLETE(16),
    UNKNOWN(-1),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): AudioCommand = byId[id] ?: UNKNOWN
    }
}

/**
 * Uma mensagem de áudio do dongle, interpretada.
 *
 * Toda carga começa por 12 bytes: formato (`decodeType`), volume (float) e
 * fluxo (`audioType`: 1 = geral, 2 = navegação). Depois vem um de três: 1 byte
 * de comando, 4 bytes de duração de abaixamento de volume, ou o PCM.
 */
sealed class CarlinkitAudio {
    abstract val decodeType: Int
    abstract val audioType: Int

    data class Command(
        val command: AudioCommand,
        val rawId: Int,
        override val decodeType: Int,
        override val audioType: Int,
    ) : CarlinkitAudio()

    /** O dongle pede para abaixar a mídia para [volume] (0..1). */
    data class Duck(val volume: Float, val durationSec: Float, override val decodeType: Int, override val audioType: Int) :
        CarlinkitAudio()

    class Pcm(
        val payload: ByteArray,
        val offset: Int,
        val length: Int,
        override val decodeType: Int,
        override val audioType: Int,
    ) : CarlinkitAudio()

    companion object {
        const val HEADER = 12

        fun parse(payload: ByteArray, length: Int): CarlinkitAudio? {
            val len = length.coerceAtMost(payload.size)
            if (len < HEADER) return null
            val b = ByteBuffer.wrap(payload, 0, len).order(ByteOrder.LITTLE_ENDIAN)
            val decodeType = b.int
            val volume = b.float
            val audioType = b.int
            val rest = len - HEADER
            return when (rest) {
                0 -> null
                1 -> (payload[HEADER].toInt() and 0xFF).let { Command(AudioCommand.fromId(it), it, decodeType, audioType) }
                4 -> Duck(volume, b.float, decodeType, audioType)
                else -> Pcm(payload, HEADER, rest, decodeType, audioType)
            }
        }
    }
}

/** Formato do PCM pelo `decodeType` do dongle. Só 4 e 5 aparecem no fio. */
data class DongleAudioFormat(val sampleRate: Int, val channels: Int) {
    companion object {
        fun of(decodeType: Int): DongleAudioFormat = when (decodeType) {
            3 -> DongleAudioFormat(8_000, 1) // chamada do Android Auto (HFP)
            5 -> DongleAudioFormat(16_000, 1) // Siri e chamada do CarPlay
            6 -> DongleAudioFormat(24_000, 1)
            7 -> DongleAudioFormat(16_000, 2)
            else -> DongleAudioFormat(48_000, 2) // 1, 2, 4: reprodução
        }
    }
}

/** Liga e desliga o microfone da central. */
interface CarlinkitMic {
    fun start(sampleRate: Int)
    fun stop()
}

/**
 * Leva o áudio do dongle ao `AudioPlayer` do LeapLink e o microfone de volta.
 *
 * Portado do roteamento de `CarlinkManager` + `DualStreamAudioManager` do
 * carlink_native, que aprendeu em campo:
 *
 * - **Roteamento em dois fatores** — o estado dos comandos *e* o formato do
 *   pacote. O dongle manda quase tudo com `audioType = 1`; só com os dois juntos
 *   o PCM da mídia que ainda chega logo depois de um `SIRI_START` não cai no
 *   canal da Siri.
 * - **Chamada pela Siri**: o `PHONECALL_START` chega ~130 ms **antes** do
 *   `SIRI_STOP`; o microfone não pode fechar no `SIRI_STOP` se há chamada.
 * - **Navegação**: depois do `NAVI_STOP` chegam ~2 s de silêncio até o
 *   `NAVI_COMPLETE`; são descartados.
 * - **Pacotes de puro silêncio** fora da navegação são descartados.
 *
 * O `AudioPlayer` é uma instância própria: o dongle não divide saída de som
 * com o AA nem com o CarPlay.
 */
class CarlinkitAudioBridge(
    private val player: AudioPlayer,
    private val mic: CarlinkitMic,
    /** Manda uma mensagem ao dongle (o microfone). */
    private val send: (ByteArray) -> Unit,
) {
    private var siri = false
    private var call = false
    private var alert = false
    private var navStopped = false
    private var micOn = false
    private var micDecodeType = 5
    private var lastIncomingDecodeType = 5
    private val formats = mutableMapOf<AudioPurpose, DongleAudioFormat>()
    private val micChunker = MicChunker()

    fun onAudio(message: CarlinkitAudio) = synchronized(this) {
        when (message) {
            is CarlinkitAudio.Command -> onCommand(message)
            is CarlinkitAudio.Duck -> player.setVolume(AudioPurpose.MEDIA, message.volume.coerceIn(0f, 1f))
            is CarlinkitAudio.Pcm -> onPcm(message)
        }
    }

    /** O microfone da central capturou [pcm]; sai em blocos de 20 ms. */
    fun onMicPcm(pcm: ByteArray) {
        val decodeType = synchronized(this) { if (!micOn) return else micDecodeType }
        synchronized(micChunker) {
            micChunker.feed(pcm, chunkBytes(decodeType)) { chunk ->
                send(CarlinkitSerializer.audio(chunk, decodeType = decodeType, audioType = MIC_AUDIO_TYPE))
            }
        }
    }

    fun release() = synchronized(this) {
        stopMic()
        for (purpose in formats.keys.toList()) player.stopPurpose(purpose)
        formats.clear()
        siri = false
        call = false
        alert = false
    }

    private fun onPcm(pcm: CarlinkitAudio.Pcm) {
        val format = DongleAudioFormat.of(pcm.decodeType)
        lastIncomingDecodeType = pcm.decodeType
        val navigation = pcm.audioType == NAVIGATION_STREAM
        if (navigation && navStopped) return
        if (!navigation && isSilent(pcm.payload, pcm.offset, pcm.length)) return
        val purpose = route(navigation, format)
        if (formats[purpose] != format) {
            // Formato novo no mesmo canal: reabre, senão o PCM sai na taxa errada.
            if (formats.containsKey(purpose)) player.stopPurpose(purpose)
            player.startPurpose(purpose, format.sampleRate, format.channels)
            formats[purpose] = format
        }
        val data = pcm.payload.copyOfRange(pcm.offset, pcm.offset + pcm.length)
        player.onAudioFrame(
            AudioFrame(AudioFrame.DIRECTION_PLAYBACK, purpose, format.sampleRate, format.channels, data),
        )
    }

    /** Os dois fatores: estado dos comandos e formato do pacote. */
    internal fun route(navigation: Boolean, format: DongleAudioFormat): AudioPurpose {
        if (navigation) return AudioPurpose.NAVIGATION
        val mono = format.channels == 1
        return when {
            call && mono && (format.sampleRate == 8_000 || format.sampleRate == 16_000) -> AudioPurpose.PHONE_CALL
            siri && mono && format.sampleRate == 16_000 -> AudioPurpose.ASSISTANT
            alert -> AudioPurpose.ALERT
            else -> AudioPurpose.MEDIA
        }
    }

    private fun onCommand(message: CarlinkitAudio.Command) {
        if (message.command != AudioCommand.MEDIA_START && message.command != AudioCommand.MEDIA_STOP) {
            OalLog.i(TAG, "áudio ← ${message.command} decodeType=${message.decodeType}")
        }
        when (message.command) {
            AudioCommand.NAVI_START, AudioCommand.TBT_START -> navStopped = false
            AudioCommand.NAVI_STOP -> navStopped = true
            AudioCommand.NAVI_COMPLETE -> stop(AudioPurpose.NAVIGATION)
            AudioCommand.SIRI_START -> {
                siri = true
                startMic(5)
            }
            AudioCommand.SIRI_STOP -> {
                siri = false
                stop(AudioPurpose.ASSISTANT)
                // Chamada iniciada pela Siri: o microfone fica com a chamada.
                if (!call) stopMic()
            }
            AudioCommand.PHONECALL_START -> {
                com.leaplink.app.diagnostics.CallTrace.event("carlinkit", "PHONECALL_START", active = true)
                call = true
                startMic(lastIncomingDecodeType)
            }
            AudioCommand.PHONECALL_STOP -> {
                com.leaplink.app.diagnostics.CallTrace.event("carlinkit", "PHONECALL_STOP", active = false)
                call = false
                stop(AudioPurpose.PHONE_CALL)
                stopMic()
            }
            AudioCommand.MEDIA_START -> player.setVolume(AudioPurpose.MEDIA, 1f)
            AudioCommand.MEDIA_STOP -> stop(AudioPurpose.MEDIA)
            AudioCommand.ALERT_START -> alert = true
            AudioCommand.ALERT_STOP -> {
                alert = false
                stop(AudioPurpose.ALERT)
            }
            AudioCommand.INPUT_CONFIG -> {
                lastIncomingDecodeType = message.decodeType
                // O dongle pediu outro formato de microfone no meio da captura.
                if (micOn && micDecodeType != message.decodeType) {
                    stopMic()
                    startMic(message.decodeType)
                }
            }
            AudioCommand.UNKNOWN -> OalLog.w(TAG, "comando de áudio desconhecido: ${message.rawId}")
            else -> Unit
        }
    }

    private fun stop(purpose: AudioPurpose) {
        if (formats.remove(purpose) != null) player.stopPurpose(purpose)
    }

    private fun startMic(decodeType: Int) {
        if (micOn && micDecodeType == decodeType) return
        if (micOn) mic.stop()
        micDecodeType = decodeType
        synchronized(micChunker) { micChunker.reset() }
        mic.start(DongleAudioFormat.of(decodeType).sampleRate)
        micOn = true
        OalLog.i(TAG, "microfone ligado (decodeType=$decodeType)")
    }

    private fun stopMic() {
        if (!micOn) return
        mic.stop()
        micOn = false
        OalLog.i(TAG, "microfone desligado")
    }

    companion object {
        private const val TAG = "CarlinkitAudio"
        private const val NAVIGATION_STREAM = 2

        /** Fluxo do microfone para o dongle: entrada de voz. */
        const val MIC_AUDIO_TYPE = 3

        /** 20 ms de PCM 16 bits mono: 320 B a 8 kHz, 640 B a 16 kHz. */
        fun chunkBytes(decodeType: Int): Int = DongleAudioFormat.of(decodeType).sampleRate / 50 * 2

        internal fun isSilent(data: ByteArray, offset: Int, length: Int): Boolean {
            for (i in offset until offset + length) if (data[i].toInt() != 0) return false
            return true
        }
    }
}

/**
 * Fatia a captura do microfone em blocos de tamanho fixo.
 *
 * O `MicCaptureManager` lê 512 amostras por vez; o buffer de entrada do dongle
 * é de 20 ms (640 B a 16 kHz) e um bloco maior é descartado inteiro pelo
 * firmware — documentado pelo carlink_native.
 */
internal class MicChunker {
    private var pending = ByteArray(0)

    fun feed(pcm: ByteArray, chunk: Int, emit: (ByteArray) -> Unit) {
        val all = pending + pcm
        var at = 0
        while (all.size - at >= chunk) {
            emit(all.copyOfRange(at, at + chunk))
            at += chunk
        }
        pending = all.copyOfRange(at, all.size)
    }

    fun reset() {
        pending = ByteArray(0)
    }
}
